package mindustryX.features.net.v2;

import arc.graphics.Color;
import mindustry.Vars;
import mindustry.content.Fx;
import mindustry.entities.Effect;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.net.NetConnection;
import net.jpountz.lz4.LZ4Compressor;
import net.jpountz.lz4.LZ4Factory;
import net.jpountz.lz4.LZ4SafeDecompressor;

import java.io.ByteArrayOutputStream;

/**
 * V2 Batched Event Framing over channel "e" (hardened with strict bounds validation P2-2
 * and configurable inner compression P2-1 to avoid double LZ4 over ArcNetProvider).
 */
public final class V2EventBatcher{
    public static final byte MAGIC = 0x45; // 'E'
    public static final byte FLAG_COMPRESSED = 1;

    public static final byte EVT_EFFECT = 1;
    public static final byte EVT_SOUND_AT = 2;
    public static final byte EVT_TRANSFER_ITEM = 3;

    public static final int MAX_EVENTS_PER_FRAME = 256;
    public static final int MAX_UNCOMPRESSED_LEN = 32768;

    private static final LZ4Compressor hcCompressor = LZ4Factory.fastestInstance().highCompressor(9);
    private static final LZ4SafeDecompressor decompressor = LZ4Factory.fastestInstance().safeDecompressor();

    private V2EventBatcher(){
    }

    /** Per-connection event batch queue. */
    public static final class ClientEventQueue{
        private final ByteArrayOutputStream raw = new ByteArrayOutputStream(1024);
        private int count = 0;

        public void clear(){
            raw.reset();
            count = 0;
        }

        public int size(){
            return count;
        }

        public void addEffect(int effectId, float x, float y, float rotation, int colorRgba){
            if(count >= MAX_EVENTS_PER_FRAME) return;
            raw.write(EVT_EFFECT);
            V2EntityCodec.writeVarInt(raw, effectId);
            V2EntityCodec.writeZigZagVarInt(raw, Math.round(x * 8f));
            V2EntityCodec.writeZigZagVarInt(raw, Math.round(y * 8f));
            int rot10 = V2EntityCodec.quantizeAngle10(rotation);
            raw.write(rot10 & 0xFF);
            raw.write((rot10 >>> 8) & 0x03);
            raw.write((colorRgba >>> 24) & 0xFF);
            raw.write((colorRgba >>> 16) & 0xFF);
            raw.write((colorRgba >>> 8) & 0xFF);
            raw.write(colorRgba & 0xFF);
            count++;
        }

        public void addSoundAt(int soundId, float x, float y, float volume, float pitch){
            if(count >= MAX_EVENTS_PER_FRAME) return;
            raw.write(EVT_SOUND_AT);
            V2EntityCodec.writeVarInt(raw, soundId);
            V2EntityCodec.writeZigZagVarInt(raw, Math.round(x * 8f));
            V2EntityCodec.writeZigZagVarInt(raw, Math.round(y * 8f));
            raw.write(Math.max(0, Math.min(255, Math.round(volume * 100f))));
            raw.write(Math.max(0, Math.min(255, Math.round(pitch * 100f))));
            count++;
        }

        public void addTransferItem(int itemId, float x, float y, int targetId){
            if(count >= MAX_EVENTS_PER_FRAME) return;
            raw.write(EVT_TRANSFER_ITEM);
            V2EntityCodec.writeVarInt(raw, itemId);
            V2EntityCodec.writeZigZagVarInt(raw, Math.round(x * 8f));
            V2EntityCodec.writeZigZagVarInt(raw, Math.round(y * 8f));
            V2EntityCodec.writeVarInt(raw, targetId);
            count++;
        }

        public byte[] buildAndReset(){
            return buildAndReset(false);
        }

        public byte[] buildAndReset(boolean compressInner){
            if(count == 0) return null;
            byte[] bodyBytes = raw.toByteArray();
            int eventCount = count;
            raw.reset();
            count = 0;

            ByteArrayOutputStream uncompressed = new ByteArrayOutputStream(bodyBytes.length + 8);
            V2EntityCodec.writeVarInt(uncompressed, eventCount);
            uncompressed.write(bodyBytes, 0, bodyBytes.length);
            byte[] plain = uncompressed.toByteArray();

            ByteArrayOutputStream frame = new ByteArrayOutputStream(plain.length + 16);
            frame.write(MAGIC);
            if(compressInner && plain.length >= 36){
                byte[] comp = new byte[hcCompressor.maxCompressedLength(plain.length)];
                int clen = hcCompressor.compress(plain, 0, plain.length, comp, 0, comp.length);
                if(clen > 0 && clen < plain.length){
                    frame.write(FLAG_COMPRESSED);
                    V2EntityCodec.writeVarInt(frame, plain.length);
                    frame.write(comp, 0, clen);
                    return frame.toByteArray();
                }
            }
            frame.write(0);
            V2EntityCodec.writeVarInt(frame, plain.length);
            frame.write(plain, 0, plain.length);
            return frame.toByteArray();
        }
    }

    /** Enqueues an effect event to all V2-active connections. */
    public static void enqueueEffectAll(Effect effect, float x, float y, float rotation, Color color){
        if(effect == null || Groups.player == null) return;
        int rgba = color != null ? color.rgba() : 0xFFFFFFFF;
        for(Player p : Groups.player){
            if(p != null && !p.isLocal() && p.con != null && p.con.hasConnected && p.con.isConnected()){
                V2Protocol.ConnectionState st = V2Protocol.getState(p.con);
                if(st != null && st.active && st.capBatch){
                    st.eventQueue.addEffect(effect.id, x, y, rotation, rgba);
                }
            }
        }
    }

    /** Flushes pending batched events to a single V2 connection over channel "e" (no double LZ4). */
    public static void flushToConnection(NetConnection con, V2Protocol.ConnectionState st){
        if(st.eventQueue.size() == 0) return;
        byte[] payload = st.eventQueue.buildAndReset(false);
        if(payload != null && payload.length > 0){
            Call.clientBinaryPacketUnreliable(con, V2Protocol.EVENT_CHANNEL, payload);
        }
    }

    /** Client-side decoder and dispatcher for batched "e" event frames (strict P2-2 bounds validation). */
    public static void decodeAndDispatch(byte[] payload){
        if(payload == null || payload.length < 3) return;
        if(payload[0] != MAGIC) return;

        int flags = payload[1] & 0xFF;
        int[] pos = {2};
        int uncompressedLen = V2EntityCodec.readVarInt(payload, pos);
        if(uncompressedLen <= 0 || uncompressedLen > MAX_UNCOMPRESSED_LEN) return;

        byte[] plain;
        if((flags & FLAG_COMPRESSED) != 0){
            int compLen = payload.length - pos[0];
            if(compLen <= 0) return;
            plain = new byte[uncompressedLen];
            int dlen;
            try{
                dlen = decompressor.decompress(payload, pos[0], compLen, plain, 0, uncompressedLen);
            }catch(RuntimeException ignored){
                return;
            }
            if(dlen != uncompressedLen) return;
        }else{
            V2EntityCodec.ensureRemaining(payload, pos[0], uncompressedLen);
            plain = new byte[uncompressedLen];
            System.arraycopy(payload, pos[0], plain, 0, uncompressedLen);
        }

        int[] p = {0};
        int eventCount = V2EntityCodec.readVarInt(plain, p);
        if(eventCount < 0 || eventCount > MAX_EVENTS_PER_FRAME) return;

        Color tmpColor = new Color();

        for(int i = 0; i < eventCount && p[0] < plain.length; i++){
            V2EntityCodec.ensureRemaining(plain, p[0], 1);
            byte opcode = plain[p[0]++];
            if(opcode == EVT_EFFECT){
                int effId = V2EntityCodec.readVarInt(plain, p);
                float x = V2EntityCodec.readZigZagVarInt(plain, p) / 8f;
                float y = V2EntityCodec.readZigZagVarInt(plain, p) / 8f;
                V2EntityCodec.ensureRemaining(plain, p[0], 6);
                int rot10 = (plain[p[0]++] & 0xFF) | ((plain[p[0]++] & 0x03) << 8);
                float rot = V2EntityCodec.dequantizeAngle10(rot10);
                int rgba = ((plain[p[0]++] & 0xFF) << 24)
                         | ((plain[p[0]++] & 0xFF) << 16)
                         | ((plain[p[0]++] & 0xFF) << 8)
                         | (plain[p[0]++] & 0xFF);
                if(!Vars.headless && effId >= 0 && effId < Effect.all.size){
                    tmpColor.set(rgba);
                    Effect.all.get(effId).at(x, y, rot, tmpColor);
                }
            }else if(opcode == EVT_SOUND_AT){
                int soundId = V2EntityCodec.readVarInt(plain, p);
                float x = V2EntityCodec.readZigZagVarInt(plain, p) / 8f;
                float y = V2EntityCodec.readZigZagVarInt(plain, p) / 8f;
                V2EntityCodec.ensureRemaining(plain, p[0], 2);
                float vol = (plain[p[0]++] & 0xFF) / 100f;
                float pitch = (plain[p[0]++] & 0xFF) / 100f;
                if(!Vars.headless && Vars.content != null){
                    var snd = mindustry.gen.Sounds.getSound(soundId);
                    if(snd != null) snd.at(x, y, pitch, vol);
                }
            }else if(opcode == EVT_TRANSFER_ITEM){
                int itemId = V2EntityCodec.readVarInt(plain, p);
                float x = V2EntityCodec.readZigZagVarInt(plain, p) / 8f;
                float y = V2EntityCodec.readZigZagVarInt(plain, p) / 8f;
                int targetId = V2EntityCodec.readVarInt(plain, p);
                if(!Vars.headless && Vars.content != null){
                    var item = Vars.content.item(itemId);
                    var target = Groups.unit.getByID(targetId);
                    if(item != null && target != null){
                        Fx.itemTransfer.at(x, y, 0f, item.color, target);
                    }
                }
            }else{
                break;
            }
        }
    }
}
