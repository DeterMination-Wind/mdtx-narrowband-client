package mindustryX.features.net.v2;

import arc.math.Mathf;
import arc.struct.IntIntMap;
import arc.struct.IntSeq;
import arc.struct.Seq;
import arc.util.io.Reads;
import arc.util.io.Writes;
import mindustry.Vars;
import mindustry.game.Team;
import mindustry.gen.EntityMapping;
import mindustry.gen.Fire;
import mindustry.gen.Groups;
import mindustry.gen.HiddenSnapshotCallPacket;
import mindustry.gen.Player;
import mindustry.gen.Puddle;
import mindustry.gen.Syncc;
import mindustry.gen.Unit;
import mindustry.gen.WorldLabel;
import mindustry.net.NetConnection;
import mindustry.type.UnitType;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * V2 D1 Bidirectional Entity Codec (hardened for public multiplayer servers):
 * - P0-1: FoW fog edge tracking (Visible->Hidden 3x chunked HiddenSnapshotCallPacket; Hidden->Visible 2x FullSpawn+AbsPos; team-switch flush)
 * - P0-2: 1-MTU chunked frame packing (<= 1280B per UDP frame; solo oversized fallback capped <= 16000B)
 * - P0-3: BIT_ABS_POS absolute quantized keyframe support (2x spawn repeat + 5s rolling absolute self-heal)
 * - P0-4: Zero-crash malicious/truncated packet bounds validation (uncompressedLen<=32768, uCount/fCount<=2048, mCount<=64, ensureRemaining)
 * - P0-5: Client entity lifecycle aligned with NetClient.readSyncEntity (Vars.player reuse, isEntityUsed, snapSync, addRemovedEntity)
 * - P1-3: Static fallback dirty-hash filtering (WorldLabel 40-cycle refresh; Fire/Puddle 100% exempt)
 * - P2-1: Optional inner LZ4 compression (compressInner=false over ArcNetProvider avoids double LZ4)
 */
public final class V2EntityCodec{
    public static final byte MAGIC = 0x56; // 'V'
    public static final byte FLAG_COMPRESSED = 1;
    public static final byte FLAG_KEEPALIVE  = 2;

    // 16-bit dirty bitmask constants
    public static final int BIT_FULL_SPAWN = 1 << 0;
    public static final int BIT_POS        = 1 << 1;
    public static final int BIT_VEL        = 1 << 2;
    public static final int BIT_ROT        = 1 << 3;
    public static final int BIT_FLAGS      = 1 << 4;
    public static final int BIT_AIM        = 1 << 5;
    public static final int BIT_HEALTH     = 1 << 6;
    public static final int BIT_MOUNTS     = 1 << 7;
    public static final int BIT_ABS_POS    = 1 << 8;

    // P0-4: Strict anti-OOM / anti-DoS hard caps
    public static final int MAX_UNCOMPRESSED_LEN = 32768;
    public static final int MAX_UNITS_PER_FRAME = 2048;
    public static final int MAX_FALLBACKS_PER_FRAME = 2048;
    public static final int MAX_MOUNTS_PER_UNIT = 64;
    public static final int MAX_SOLO_FALLBACK_FRAME_BYTES = 16000;
    public static final int MAX_HIDDEN_IDS_PER_PACKET = 280;

    private static final int MAX_BUILTIN_UNIT_CLASS_ID = 63;

    private static final LZ4Compressor hcCompressor = LZ4Factory.fastestInstance().highCompressor(9);
    private static final LZ4SafeDecompressor decompressor = LZ4Factory.fastestInstance().safeDecompressor();

    private V2EntityCodec(){
    }

    /** Serializable unit delta/spawn/keyframe record for SoA columnar encoding & decoding. */
    public static final class UnitRecord{
        public int uid;
        public int dirtyMask;

        // Static fields (only transmitted when BIT_FULL_SPAWN is set)
        public int classId;
        public int typeId;
        public int teamId;

        // Dynamic fields
        public float x, y;           // absolute on encode (or delta on decode when !FULL_SPAWN && !ABS_POS)
        public float baseX, baseY;   // shadow base on encode
        public float vx, vy;
        public float baseVx, baseVy;
        public float rotation;
        public float aimX, aimY;     // absolute on encode; relative to unit on decode
        public float health, shield;

        // Merged 1-bit flags
        public boolean isShooting;
        public boolean updateBuilding;
        public boolean spawnedByCore;
        public boolean sharedAim = true;

        // Weapon mounts
        public int mountCount;
        public boolean[] mountShoot;
        public boolean[] mountRotate;
        public float[] mountAimX;    // absolute on encode; relative to unit on decode (only when !sharedAim)
        public float[] mountAimY;
    }

    /** Fallback record carrying raw native writeSync/readSync bytes for non-Unit or extended/Mod entities. */
    public static final class FallbackRecord{
        public int entityId;
        public int classId;
        public byte[] rawSyncBytes;

        public FallbackRecord(int entityId, int classId, byte[] rawSyncBytes){
            this.entityId = entityId;
            this.classId = classId;
            this.rawSyncBytes = rawSyncBytes;
        }
    }

    /** Decoded V2 frame container. */
    public static final class DecodedFrame{
        public boolean keepalive;
        public final List<UnitRecord> units = new ArrayList<>();
        public final List<FallbackRecord> fallbacks = new ArrayList<>();
    }

    // =========================================================================
    // Quantization Helpers
    // =========================================================================

    public static int quantizePos8(float v){
        return Math.round(v * 8f);
    }

    public static float dequantizePos8(int q){
        return q * 0.125f;
    }

    public static float reconstructPos(float base, float target){
        return base + dequantizePos8(quantizePos8(target - base));
    }

    public static int quantizeVel16(float v){
        return Math.round(v * 16f);
    }

    public static float dequantizeVel16(int q){
        return q * 0.0625f;
    }

    public static float reconstructVel(float base, float target){
        return base + dequantizeVel16(quantizeVel16(target - base));
    }

    public static int quantizeAngle10(float deg){
        float m = Mathf.mod(deg, 360f);
        return Math.round(m * (1024f / 360f)) & 0x3FF;
    }

    public static float dequantizeAngle10(int q10){
        return (q10 & 0x3FF) * (360f / 1024f);
    }

    public static float reconstructAngle(float deg){
        return dequantizeAngle10(quantizeAngle10(deg));
    }

    public static int quantizeAim2(float rel){
        return Math.round(rel * 2f);
    }

    public static float dequantizeAim2(int q){
        return q * 0.5f;
    }

    // =========================================================================
    // Server-side Game World Snapshot Encoder (FoW + 1-MTU Chunking + P1-1/P1-3)
    // =========================================================================

    public static List<byte[]> encodeSnapshotsForConnection(
        Player player, V2Protocol.ConnectionState st, long nowMs, float drThreshold,
        boolean needKeepalive, boolean compressInner, int maxWireBytes){

        List<UnitRecord> units = new ArrayList<>(64);
        List<FallbackRecord> fallbacks = new ArrayList<>(16);

        boolean fog = Vars.state != null && Vars.state.rules != null && Vars.state.rules.fog;
        Team playerTeam = player.team();

        // P0-1: FoW team-switch handling
        if(fog && st.lastTeam != playerTeam){
            if(st.lastTeam != null){
                st.fogSwitchHiddenRetries = 3;
                st.fogVisibleUnitIds.clear();
                st.fogHiddenRetries.clear();
                st.predictor.clear();
            }
            st.lastTeam = playerTeam;
        }

        IntSeq hiddenToSend = fog ? new IntSeq(32) : null;

        ByteArrayOutputStream rawFallbackOut = new ByteArrayOutputStream(256);
        DataOutputStream rawFallbackData = new DataOutputStream(rawFallbackOut);
        Writes rawFallbackWrites = new Writes(rawFallbackData);

        for(Syncc entity : Groups.sync){
            int eid = entity.id();
            boolean forceReveal = false;

            if(fog){
                if(entity.isSyncHidden(playerTeam)){
                    // Visible -> Hidden edge: schedule 3-cycle hiddenSnapshot retries
                    if(st.fogVisibleUnitIds.remove(eid)){
                        st.fogHiddenRetries.put(eid, 3);
                    }
                    if(st.fogSwitchHiddenRetries > 0){
                        hiddenToSend.add(eid);
                    }
                    continue;
                }else{
                    // Hidden -> Visible edge: force 2-cycle full spawn + absolute keyframe
                    if(st.fogVisibleUnitIds.add(eid)){
                        forceReveal = true;
                    }
                    st.fogHiddenRetries.remove(eid);
                }
            }

            if(entity instanceof Unit u && isStandardV2Unit(u)){
                UnitRecord rec = new UnitRecord();
                int eval = st.predictor.evaluateUnit(u, player.con, nowMs, st.syncTick, drThreshold, forceReveal, rec);
                if(eval == V2DeadReckoning.EVAL_V2_RECORD){
                    units.add(rec);
                }else if(eval == V2DeadReckoning.EVAL_FALLBACK_NATIVE){
                    rawFallbackOut.reset();
                    entity.beforeWrite();
                    entity.writeSync(rawFallbackWrites);
                    fallbacks.add(new FallbackRecord(eid, entity.classId() & 0xFF, rawFallbackOut.toByteArray()));
                }
            }else{
                // P1-3: Fire & Puddle 100% exempt; WorldLabel dirty-hash filtered with 40-cycle rolling refresh
                rawFallbackOut.reset();
                entity.beforeWrite();
                entity.writeSync(rawFallbackWrites);
                byte[] rawBytes = rawFallbackOut.toByteArray();

                if(entity instanceof WorldLabel && !(entity instanceof Fire) && !(entity instanceof Puddle)){
                    int h = Arrays.hashCode(rawBytes);
                    int prevHash = st.staticFallbackHashes.get(eid, Integer.MIN_VALUE);
                    boolean rolling = ((eid + st.syncTick) % 40) == 0;
                    if(prevHash == h && !rolling){
                        continue;
                    }
                    st.staticFallbackHashes.put(eid, h);
                }

                fallbacks.add(new FallbackRecord(eid, entity.classId() & 0xFF, rawBytes));
            }
        }

        // P0-1: Flush FoW hidden retries (<= 280 IDs per HiddenSnapshotCallPacket)
        if(fog){
            if(st.fogSwitchHiddenRetries > 0){
                st.fogSwitchHiddenRetries--;
            }
            if(st.fogHiddenRetries.size > 0){
                IntSeq doneIds = new IntSeq(16);
                for(IntIntMap.Entry e : st.fogHiddenRetries.entries()){
                    hiddenToSend.add(e.key);
                    int left = e.value - 1;
                    if(left <= 0){
                        doneIds.add(e.key);
                    }else{
                        e.value = left;
                    }
                }
                for(int i = 0; i < doneIds.size; i++){
                    st.fogHiddenRetries.remove(doneIds.get(i), 0);
                }
            }
            if(hiddenToSend.size > 0 && Vars.net != null){
                sendChunkedHiddenSnapshots(player.con, hiddenToSend);
            }
        }

        st.predictor.pruneStale(st.syncTick);

        if(units.isEmpty() && fallbacks.isEmpty()){
            if(!needKeepalive) return null;
            List<byte[]> ka = new ArrayList<>(1);
            ka.add(new byte[]{MAGIC, FLAG_KEEPALIVE, 0});
            return ka;
        }

        return encodeFramesChunked(units, fallbacks, compressInner, maxWireBytes);
    }

    private static void sendChunkedHiddenSnapshots(NetConnection con, IntSeq allIds){
        Seq<NetConnection> target = new Seq<>(false, 1);
        target.add(con);
        int offset = 0;
        while(offset < allIds.size){
            int chunkLen = Math.min(MAX_HIDDEN_IDS_PER_PACKET, allIds.size - offset);
            IntSeq chunk = new IntSeq(chunkLen);
            for(int i = 0; i < chunkLen; i++){
                chunk.add(allIds.get(offset + i));
            }
            HiddenSnapshotCallPacket pkt = new HiddenSnapshotCallPacket();
            pkt.ids = chunk;
            Vars.net.send(pkt, target, false);
            offset += chunkLen;
        }
    }

    private static boolean isStandardV2Unit(Unit u){
        int cid = u.classId() & 0xFF;
        return cid <= MAX_BUILTIN_UNIT_CLASS_ID && u.type != null;
    }

    // =========================================================================
    // P0-2: 1-MTU Chunked Frame Packer (<= 1280B; solo oversized fallback <= 16000B)
    // =========================================================================

    public static List<byte[]> encodeFramesChunked(
        List<UnitRecord> units, List<FallbackRecord> fallbacks, boolean compressInner, int maxWireBytes){

        List<byte[]> result = new ArrayList<>();
        if(units.isEmpty() && fallbacks.isEmpty()){
            result.add(new byte[]{MAGIC, FLAG_KEEPALIVE, 0});
            return result;
        }

        int budget = Math.max(256, maxWireBytes);
        List<UnitRecord> sorted = new ArrayList<>(units);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.uid, b.uid));

        // 1. Pack units into <= budget frames
        int uIdx = 0;
        int uTotal = sorted.size();
        while(uIdx < uTotal){
            int batchEst = 8;
            int end = uIdx;
            int softLimit = compressInner ? (budget * 2) : (budget - 48);
            while(end < uTotal && (end - uIdx) < MAX_UNITS_PER_FRAME){
                int itemEst = estimateUnitBytes(sorted.get(end));
                if(end > uIdx && batchEst + itemEst > softLimit) break;
                batchEst += itemEst;
                end++;
            }

            // Encode and shrink if actual encoded wire size exceeds budget
            while(end > uIdx){
                List<UnitRecord> slice = sorted.subList(uIdx, end);
                byte[] wire = encodeFrame(slice, Collections.emptyList(), compressInner);
                if(wire.length <= budget || (end - uIdx) == 1){
                    result.add(wire);
                    uIdx = end;
                    break;
                }
                // Shrink proportionally (at least by 1)
                int newCount = Math.max(1, (int)((end - uIdx) * (budget * 0.85 / wire.length)));
                if(newCount >= (end - uIdx)) newCount = (end - uIdx) - 1;
                end = uIdx + newCount;
            }
        }

        // 2. Pack fallbacks into <= budget frames (allowing solo oversized fallback <= 16000B)
        int fIdx = 0;
        int fTotal = fallbacks.size();
        while(fIdx < fTotal){
            int batchEst = 8;
            int end = fIdx;
            int softLimit = compressInner ? (budget * 2) : (budget - 48);
            while(end < fTotal && (end - fIdx) < MAX_FALLBACKS_PER_FRAME){
                FallbackRecord fb = fallbacks.get(end);
                int itemEst = 8 + (fb.rawSyncBytes != null ? fb.rawSyncBytes.length : 0);
                if(end > fIdx && batchEst + itemEst > softLimit) break;
                batchEst += itemEst;
                end++;
            }

            while(end > fIdx){
                List<FallbackRecord> slice = fallbacks.subList(fIdx, end);
                byte[] wire = encodeFrame(Collections.emptyList(), slice, compressInner);
                if(wire.length <= budget){
                    result.add(wire);
                    fIdx = end;
                    break;
                }
                if((end - fIdx) == 1){
                    // Solo oversized fallback: emit only if <= MAX_SOLO_FALLBACK_FRAME_BYTES
                    if(wire.length <= MAX_SOLO_FALLBACK_FRAME_BYTES){
                        result.add(wire);
                    }
                    fIdx = end;
                    break;
                }
                int newCount = Math.max(1, (end - fIdx) / 2);
                end = fIdx + newCount;
            }
        }

        return result;
    }

    private static int estimateUnitBytes(UnitRecord r){
        int m = r.dirtyMask;
        int est = 4; // uid delta + 2B dirtyMask
        if((m & BIT_FULL_SPAWN) != 0) est += 4;
        if((m & BIT_FLAGS) != 0) est += 1;
        if((m & BIT_POS) != 0) est += 4;
        if((m & BIT_VEL) != 0) est += 3;
        if((m & BIT_ROT) != 0) est += 2;
        if((m & BIT_AIM) != 0) est += 3;
        if((m & BIT_HEALTH) != 0) est += 4;
        if((m & BIT_MOUNTS) != 0) est += r.sharedAim ? 3 : (3 + r.mountCount * 3);
        return est;
    }

    // =========================================================================
    // Core SoA Columnar Encoder & Decoder
    // =========================================================================

    public static byte[] encodeFrame(List<UnitRecord> units, List<FallbackRecord> fallbacks){
        return encodeFrame(units, fallbacks, true);
    }

    public static byte[] encodeFrame(List<UnitRecord> units, List<FallbackRecord> fallbacks, boolean compressInner){
        if(units.isEmpty() && fallbacks.isEmpty()){
            return new byte[]{MAGIC, FLAG_KEEPALIVE, 0};
        }

        List<UnitRecord> sorted = new ArrayList<>(units);
        Collections.sort(sorted, (a, b) -> Integer.compare(a.uid, b.uid));

        ByteArrayOutputStream body = new ByteArrayOutputStream(Math.max(64, sorted.size() * 12 + fallbacks.size() * 32));

        int uCount = sorted.size();
        int fCount = fallbacks.size();
        writeVarInt(body, uCount);
        writeVarInt(body, fCount);

        // Column 1: Sorted UID VarInt deltas
        int prevUid = 0;
        for(int i = 0; i < uCount; i++){
            int uid = sorted.get(i).uid;
            writeVarInt(body, uid - prevUid);
            prevUid = uid;
        }

        // Column 2: 16-bit dirty masks
        for(int i = 0; i < uCount; i++){
            int mask = sorted.get(i).dirtyMask;
            body.write(mask & 0xFF);
            body.write((mask >>> 8) & 0xFF);
        }

        // Column 3: Static spawn fields (only for BIT_FULL_SPAWN)
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_FULL_SPAWN) != 0){
                body.write(r.classId & 0xFF);
                writeVarInt(body, r.typeId);
                body.write(r.teamId & 0xFF);
            }
        }

        // Column 4: 1-bit merged boolean flags (only for BIT_FLAGS)
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_FLAGS) != 0){
                int b = (r.isShooting ? 1 : 0)
                      | (r.updateBuilding ? 2 : 0)
                      | (r.spawnedByCore ? 4 : 0)
                      | (r.sharedAim ? 8 : 0);
                body.write(b);
            }
        }

        // Column 5: 1/8 px quantized position (absolute when BIT_FULL_SPAWN or BIT_ABS_POS, else relative delta)
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_POS) != 0){
                boolean abs = (r.dirtyMask & (BIT_FULL_SPAWN | BIT_ABS_POS)) != 0;
                int dx8 = quantizePos8(abs ? r.x : (r.x - r.baseX));
                int dy8 = quantizePos8(abs ? r.y : (r.y - r.baseY));
                writeZigZagVarInt(body, dx8);
                writeZigZagVarInt(body, dy8);
            }
        }

        // Column 6: 1/16 px/frame quantized velocity (absolute when BIT_FULL_SPAWN or BIT_ABS_POS, else relative delta)
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_VEL) != 0){
                boolean abs = (r.dirtyMask & (BIT_FULL_SPAWN | BIT_ABS_POS)) != 0;
                int dvx16 = quantizeVel16(abs ? r.vx : (r.vx - r.baseVx));
                int dvy16 = quantizeVel16(abs ? r.vy : (r.vy - r.baseVy));
                writeZigZagVarInt(body, dvx16);
                writeZigZagVarInt(body, dvy16);
            }
        }

        // Column 7: 10-bit tightly bit-packed rotation angles
        int bitBuf = 0;
        int bitCount = 0;
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_ROT) != 0){
                int q10 = quantizeAngle10(r.rotation);
                bitBuf |= (q10 << bitCount);
                bitCount += 10;
                while(bitCount >= 8){
                    body.write(bitBuf & 0xFF);
                    bitBuf >>>= 8;
                    bitCount -= 8;
                }
            }
        }
        if(bitCount > 0){
            body.write(bitBuf & 0xFF);
        }

        // Column 8: Relative aimX / aimY in 1/2 px (ZigZag VarInt)
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_AIM) != 0){
                writeZigZagVarInt(body, quantizeAim2(r.aimX - r.x));
                writeZigZagVarInt(body, quantizeAim2(r.aimY - r.y));
            }
        }

        // Column 9: Health & Shield (1/4 HP quantized VarInt)
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_HEALTH) != 0){
                writeVarInt(body, Math.max(0, Math.round(r.health * 4f)));
                writeVarInt(body, Math.max(0, Math.round(r.shield * 4f)));
            }
        }

        // Column 10: Weapon mounts with sharedAim deduplication
        for(int i = 0; i < uCount; i++){
            UnitRecord r = sorted.get(i);
            if((r.dirtyMask & BIT_MOUNTS) != 0){
                int mCount = Math.max(0, Math.min(r.mountCount, MAX_MOUNTS_PER_UNIT));
                writeVarInt(body, (mCount << 1) | (r.sharedAim ? 1 : 0));
                int mByte = 0, shift = 0;
                for(int m = 0; m < mCount; m++){
                    int sBit = (r.mountShoot != null && m < r.mountShoot.length && r.mountShoot[m]) ? 1 : 0;
                    int rBit = (r.mountRotate != null && m < r.mountRotate.length && r.mountRotate[m]) ? 2 : 0;
                    mByte |= ((sBit | rBit) << shift);
                    shift += 2;
                    if(shift == 8){
                        body.write(mByte);
                        mByte = 0;
                        shift = 0;
                    }
                }
                if(shift > 0) body.write(mByte);

                if(!r.sharedAim){
                    for(int m = 0; m < mCount; m++){
                        float mx = (r.mountAimX != null && m < r.mountAimX.length) ? r.mountAimX[m] : r.aimX;
                        float my = (r.mountAimY != null && m < r.mountAimY.length) ? r.mountAimY[m] : r.aimY;
                        writeZigZagVarInt(body, quantizeAim2(mx - r.x));
                        writeZigZagVarInt(body, quantizeAim2(my - r.y));
                    }
                }
            }
        }

        // Fallback section for non-Unit entities & unknown/extended Mod entities
        for(int i = 0; i < fCount; i++){
            FallbackRecord fb = fallbacks.get(i);
            writeIntBE(body, fb.entityId);
            body.write(fb.classId & 0xFF);
            int len = fb.rawSyncBytes != null ? fb.rawSyncBytes.length : 0;
            writeVarInt(body, len);
            if(len > 0) body.write(fb.rawSyncBytes, 0, len);
        }

        byte[] plain = body.toByteArray();
        ByteArrayOutputStream frame = new ByteArrayOutputStream(plain.length + 16);
        frame.write(MAGIC);

        if(compressInner && plain.length >= 36){
            byte[] comp = new byte[hcCompressor.maxCompressedLength(plain.length)];
            int clen = hcCompressor.compress(plain, 0, plain.length, comp, 0, comp.length);
            if(clen > 0 && clen < plain.length){
                frame.write(FLAG_COMPRESSED);
                writeVarInt(frame, plain.length);
                frame.write(comp, 0, clen);
                return frame.toByteArray();
            }
        }

        frame.write(0);
        writeVarInt(frame, plain.length);
        frame.write(plain, 0, plain.length);
        return frame.toByteArray();
    }

    /** P0-4: Zero-crash bounds-validated decoder (no OOM or ArrayIndexOutOfBoundsException on malicious/truncated input). */
    public static DecodedFrame decodeFrame(byte[] payload){
        DecodedFrame out = new DecodedFrame();
        if(payload == null || payload.length < 3 || payload[0] != MAGIC){
            throw new IllegalArgumentException("Invalid V2 frame header");
        }

        int flags = payload[1] & 0xFF;
        if((flags & FLAG_KEEPALIVE) != 0){
            out.keepalive = true;
            return out;
        }

        int[] pos = {2};
        int uncompressedLen = readVarInt(payload, pos);
        if(uncompressedLen < 0 || uncompressedLen > MAX_UNCOMPRESSED_LEN){
            throw new IllegalArgumentException("Invalid V2 uncompressed length: " + uncompressedLen);
        }

        byte[] plain;
        if((flags & FLAG_COMPRESSED) != 0){
            int compLen = payload.length - pos[0];
            if(compLen <= 0){
                throw new IllegalArgumentException("Truncated compressed V2 payload");
            }
            plain = new byte[uncompressedLen];
            int dlen;
            try{
                dlen = decompressor.decompress(payload, pos[0], compLen, plain, 0, uncompressedLen);
            }catch(RuntimeException e){
                throw new IllegalArgumentException("Corrupt V2 LZ4 payload", e);
            }
            if(dlen != uncompressedLen){
                throw new IllegalArgumentException("V2 LZ4 decompress length mismatch: " + dlen + " != " + uncompressedLen);
            }
        }else{
            ensureRemaining(payload, pos[0], uncompressedLen);
            plain = new byte[uncompressedLen];
            System.arraycopy(payload, pos[0], plain, 0, uncompressedLen);
        }

        int[] p = {0};
        int uCount = readVarInt(plain, p);
        int fCount = readVarInt(plain, p);
        if(uCount < 0 || uCount > MAX_UNITS_PER_FRAME){
            throw new IllegalArgumentException("Invalid V2 unit count: " + uCount);
        }
        if(fCount < 0 || fCount > MAX_FALLBACKS_PER_FRAME){
            throw new IllegalArgumentException("Invalid V2 fallback count: " + fCount);
        }

        List<UnitRecord> units = out.units;
        int prevUid = 0;
        for(int i = 0; i < uCount; i++){
            UnitRecord r = new UnitRecord();
            prevUid += readVarInt(plain, p);
            r.uid = prevUid;
            units.add(r);
        }

        // Column 2: 16-bit dirty masks
        ensureRemaining(plain, p[0], uCount * 2);
        for(int i = 0; i < uCount; i++){
            int lo = plain[p[0]++] & 0xFF;
            int hi = plain[p[0]++] & 0xFF;
            units.get(i).dirtyMask = lo | (hi << 8);
        }

        // Column 3: Static spawn fields
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_FULL_SPAWN) != 0){
                r.classId = readByteU(plain, p);
                r.typeId = readVarInt(plain, p);
                r.teamId = readByteU(plain, p);
            }
        }

        // Column 4: Merged 1-bit flags
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_FLAGS) != 0){
                int b = readByteU(plain, p);
                r.isShooting = (b & 1) != 0;
                r.updateBuilding = (b & 2) != 0;
                r.spawnedByCore = (b & 4) != 0;
                r.sharedAim = (b & 8) != 0;
            }
        }

        // Column 5: 1/8 px quantized position
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_POS) != 0){
                r.x = dequantizePos8(readZigZagVarInt(plain, p));
                r.y = dequantizePos8(readZigZagVarInt(plain, p));
            }
        }

        // Column 6: 1/16 px/frame quantized velocity
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_VEL) != 0){
                r.vx = dequantizeVel16(readZigZagVarInt(plain, p));
                r.vy = dequantizeVel16(readZigZagVarInt(plain, p));
            }
        }

        // Column 7: 10-bit tightly bit-packed angles
        int bitBuf = 0;
        int bitCount = 0;
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_ROT) != 0){
                while(bitCount < 10){
                    bitBuf |= (readByteU(plain, p) << bitCount);
                    bitCount += 8;
                }
                int q10 = bitBuf & 0x3FF;
                bitBuf >>>= 10;
                bitCount -= 10;
                r.rotation = dequantizeAngle10(q10);
            }
        }

        // Column 8: Relative aimX / aimY in 1/2 px
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_AIM) != 0){
                r.aimX = dequantizeAim2(readZigZagVarInt(plain, p));
                r.aimY = dequantizeAim2(readZigZagVarInt(plain, p));
            }
        }

        // Column 9: Health & Shield
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_HEALTH) != 0){
                r.health = readVarInt(plain, p) * 0.25f;
                r.shield = readVarInt(plain, p) * 0.25f;
            }
        }

        // Column 10: Weapon mounts
        for(int i = 0; i < uCount; i++){
            UnitRecord r = units.get(i);
            if((r.dirtyMask & BIT_MOUNTS) != 0){
                int header = readVarInt(plain, p);
                int mCount = header >>> 1;
                if(mCount < 0 || mCount > MAX_MOUNTS_PER_UNIT){
                    throw new IllegalArgumentException("Invalid V2 mount count: " + mCount);
                }
                boolean sharedAim = (header & 1) != 0;
                r.mountCount = mCount;
                r.sharedAim = sharedAim;
                r.mountShoot = new boolean[mCount];
                r.mountRotate = new boolean[mCount];

                int mByte = 0, shift = 8;
                for(int m = 0; m < mCount; m++){
                    if(shift == 8){
                        mByte = readByteU(plain, p);
                        shift = 0;
                    }
                    int bits = (mByte >>> shift) & 0x03;
                    r.mountShoot[m] = (bits & 1) != 0;
                    r.mountRotate[m] = (bits & 2) != 0;
                    shift += 2;
                }

                if(!sharedAim){
                    r.mountAimX = new float[mCount];
                    r.mountAimY = new float[mCount];
                    for(int m = 0; m < mCount; m++){
                        r.mountAimX[m] = dequantizeAim2(readZigZagVarInt(plain, p));
                        r.mountAimY[m] = dequantizeAim2(readZigZagVarInt(plain, p));
                    }
                }
            }
        }

        // Fallback section
        for(int i = 0; i < fCount; i++){
            int eid = readIntBE(plain, p);
            int cid = readByteU(plain, p);
            int len = readVarInt(plain, p);
            ensureRemaining(plain, p[0], len);
            byte[] raw = new byte[len];
            if(len > 0){
                System.arraycopy(plain, p[0], raw, 0, len);
                p[0] += len;
            }
            out.fallbacks.add(new FallbackRecord(eid, cid, raw));
        }

        return out;
    }

    /** P0-5: Client-side decode + apply strictly aligned with NetClient.readSyncEntity() lifecycle. */
    public static void decodeAndApply(byte[] payload){
        DecodedFrame frame = decodeFrame(payload);
        if(frame.keepalive) return;

        for(UnitRecord rec : frame.units){
            Syncc existing = Groups.sync.getByID(rec.uid);
            Unit unit = (existing instanceof Unit u) ? u : null;
            boolean created = false, add = false;

            if(unit == null && (rec.dirtyMask & BIT_FULL_SPAWN) != 0){
                // P0-5: Prevent out-of-order UDP packet from reviving an already-removed/dead unit
                if(Vars.netClient != null && Vars.netClient.isEntityUsed(rec.uid)){
                    continue;
                }
                var prov = EntityMapping.map(rec.classId & 0xFF);
                if(prov != null){
                    Object obj = prov.get();
                    if(obj instanceof Unit u){
                        u.id(rec.uid);
                        if(Vars.content != null){
                            UnitType ut = Vars.content.unit(rec.typeId);
                            if(ut != null) u.type(ut);
                        }
                        if(rec.teamId >= 0 && rec.teamId < Team.all.length){
                            u.team(Team.all[rec.teamId]);
                        }
                        unit = u;
                        created = true;
                        add = true;
                    }
                }
            }

            if(unit != null){
                V2DeadReckoning.applyToUnit(unit, rec);
                if(created){
                    unit.snapSync();
                }
                if(add){
                    unit.add();
                    if(Vars.netClient != null){
                        Vars.netClient.addRemovedEntity(unit.id());
                    }
                }
            }
        }

        for(FallbackRecord fb : frame.fallbacks){
            Syncc entity = Groups.sync.getByID(fb.entityId);
            boolean add = false, created = false;

            // P0-5: Reuse local Vars.player if id matches
            if(entity == null && Vars.player != null && fb.entityId == Vars.player.id()){
                entity = Vars.player;
                add = true;
            }

            if(entity == null){
                var prov = EntityMapping.map(fb.classId & 0xFF);
                if(prov == null) continue;
                Object obj = prov.get();
                if(!(obj instanceof Syncc s)) continue;
                entity = s;
                entity.id(fb.entityId);
                if(Vars.netClient == null || !Vars.netClient.isEntityUsed(entity.id())){
                    add = true;
                }
                created = true;
            }

            if(fb.rawSyncBytes != null){
                Reads reads = new Reads(new DataInputStream(new ByteArrayInputStream(fb.rawSyncBytes)));
                entity.readSync(reads);
            }
            if(created){
                entity.snapSync();
            }
            if(add){
                entity.add();
                if(Vars.netClient != null){
                    Vars.netClient.addRemovedEntity(entity.id());
                }
            }
        }
    }

    // =========================================================================
    // Bounds-Checked VarInt / ZigZag / Primitive Helpers (P0-4, P2-2)
    // =========================================================================

    static void ensureRemaining(byte[] buf, int offset, int need){
        if(need < 0 || offset < 0 || offset > buf.length || need > buf.length - offset){
            throw new IllegalArgumentException("Truncated V2 payload (offset=" + offset + ", need=" + need + ", len=" + buf.length + ")");
        }
    }

    static int readByteU(byte[] buf, int[] pos){
        ensureRemaining(buf, pos[0], 1);
        return buf[pos[0]++] & 0xFF;
    }

    static void writeVarInt(ByteArrayOutputStream out, int value){
        int v = value;
        while((v & ~0x7F) != 0){
            out.write((v & 0x7F) | 0x80);
            v >>>= 7;
        }
        out.write(v & 0x7F);
    }

    static int readVarInt(byte[] buf, int[] pos){
        int result = 0;
        int shift = 0;
        while(pos[0] < buf.length){
            int b = buf[pos[0]++] & 0xFF;
            result |= (b & 0x7F) << shift;
            if((b & 0x80) == 0) return result;
            shift += 7;
            if(shift > 35) throw new IllegalArgumentException("VarInt overflow");
        }
        throw new IllegalArgumentException("Truncated VarInt");
    }

    static void writeZigZagVarInt(ByteArrayOutputStream out, int value){
        writeVarInt(out, (value << 1) ^ (value >> 31));
    }

    static int readZigZagVarInt(byte[] buf, int[] pos){
        int u = readVarInt(buf, pos);
        return (u >>> 1) ^ -(u & 1);
    }

    private static void writeIntBE(ByteArrayOutputStream out, int v){
        out.write((v >>> 24) & 0xFF);
        out.write((v >>> 16) & 0xFF);
        out.write((v >>> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private static int readIntBE(byte[] buf, int[] pos){
        ensureRemaining(buf, pos[0], 4);
        int i = pos[0];
        pos[0] = i + 4;
        return ((buf[i] & 0xFF) << 24)
             | ((buf[i + 1] & 0xFF) << 16)
             | ((buf[i + 2] & 0xFF) << 8)
             | (buf[i + 3] & 0xFF);
    }
}
