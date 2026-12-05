import arc.math.Angles;
import mindustryX.features.net.v2.V2EntityCodec;
import mindustryX.features.net.v2.V2EntityCodec.DecodedFrame;
import mindustryX.features.net.v2.V2EntityCodec.FallbackRecord;
import mindustryX.features.net.v2.V2EntityCodec.UnitRecord;
import mindustryX.features.net.v2.V2EventBatcher;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

public class V2CodecRoundTripTest{
    public static void main(String[] args){
        Random rng = new Random(20261205L);
        final int N = 500;

        // Build 500 realistic units
        List<UnitRecord> spawnUnits = new ArrayList<>(N);
        for(int i = 0; i < N; i++){
            UnitRecord r = new UnitRecord();
            r.uid = 1000 + i * 2 + rng.nextInt(2);
            r.dirtyMask = V2EntityCodec.BIT_FULL_SPAWN
                        | V2EntityCodec.BIT_ABS_POS
                        | V2EntityCodec.BIT_POS
                        | V2EntityCodec.BIT_VEL
                        | V2EntityCodec.BIT_ROT
                        | V2EntityCodec.BIT_FLAGS
                        | V2EntityCodec.BIT_AIM
                        | V2EntityCodec.BIT_HEALTH
                        | V2EntityCodec.BIT_MOUNTS;
            r.classId = (i % 6);
            r.typeId = (i % 24);
            r.teamId = (i % 2) + 1;
            r.x = rng.nextFloat() * 2048f;
            r.y = rng.nextFloat() * 2048f;
            r.vx = (rng.nextFloat() - 0.5f) * 6f;
            r.vy = (rng.nextFloat() - 0.5f) * 6f;
            r.rotation = rng.nextFloat() * 360f;
            r.aimX = r.x + (rng.nextFloat() - 0.5f) * 200f;
            r.aimY = r.y + (rng.nextFloat() - 0.5f) * 200f;
            r.health = 50f + rng.nextInt(5000);
            r.shield = (i % 4 == 0) ? rng.nextInt(800) : 0f;
            r.isShooting = (i % 3 == 0);
            r.updateBuilding = (i % 10 == 0);
            r.spawnedByCore = (i % 5 == 0);

            int mCount = (i >= 450) ? 6 : ((i % 2 == 0) ? 2 : 1);
            r.mountCount = mCount;
            r.sharedAim = (i % 7 != 0);
            r.mountShoot = new boolean[mCount];
            r.mountRotate = new boolean[mCount];
            if(!r.sharedAim){
                r.mountAimX = new float[mCount];
                r.mountAimY = new float[mCount];
            }
            for(int m = 0; m < mCount; m++){
                r.mountShoot[m] = r.isShooting && ((m & 1) == 0);
                r.mountRotate[m] = true;
                if(!r.sharedAim){
                    r.mountAimX[m] = r.x + (rng.nextFloat() - 0.5f) * 180f;
                    r.mountAimY[m] = r.y + (rng.nextFloat() - 0.5f) * 180f;
                }
            }
            spawnUnits.add(r);
        }
        spawnUnits.sort((a, b) -> Integer.compare(a.uid, b.uid));

        List<FallbackRecord> fallbacks = new ArrayList<>();
        for(int f = 0; f < 20; f++){
            byte[] raw = new byte[40 + (f % 3) * 16];
            rng.nextBytes(raw);
            fallbacks.add(new FallbackRecord(90000 + f, (f % 3 == 0) ? 12 : ((f % 3 == 1) ? 35 : 200), raw));
        }

        // =====================================================================
        // 1. P2-1 Dual-mode (compressInner=true & compressInner=false) Roundtrip
        // =====================================================================
        for(boolean comp : new boolean[]{true, false}){
            byte[] wire = V2EntityCodec.encodeFrame(spawnUnits, fallbacks, comp);
            DecodedFrame dec = V2EntityCodec.decodeFrame(wire);
            if(dec.units.size() != N || dec.fallbacks.size() != fallbacks.size()){
                throw new AssertionError("Dual-mode count mismatch comp=" + comp);
            }
            float maxPosErr = 0f, maxRotErr = 0f;
            for(int i = 0; i < N; i++){
                UnitRecord o = spawnUnits.get(i), d = dec.units.get(i);
                maxPosErr = Math.max(maxPosErr, Math.max(Math.abs(o.x - d.x), Math.abs(o.y - d.y)));
                maxRotErr = Math.max(maxRotErr, Angles.angleDist(o.rotation, d.rotation));
            }
            if(maxPosErr > 0.125f || maxRotErr > 0.36f){
                throw new AssertionError("Precision error comp=" + comp + " pos=" + maxPosErr + " rot=" + maxRotErr);
            }
            System.out.printf("[PASS] Dual-mode (compressInner=%-5s): wire=%d B (%.2f B/u), maxPosErr=%.4f px, maxRotErr=%.3f deg%n",
                comp, wire.length, (double)wire.length / N, maxPosErr, maxRotErr);
        }

        // =====================================================================
        // 2. P0-2: 1-MTU Chunking (<= 1280B) + Solo Oversized Fallback (<= 16000B)
        // =====================================================================
        List<FallbackRecord> withOversized = new ArrayList<>(fallbacks);
        byte[] hugeFallback = new byte[4000];
        rng.nextBytes(hugeFallback);
        withOversized.add(new FallbackRecord(99999, 201, hugeFallback));

        for(boolean comp : new boolean[]{false, true}){
            List<byte[]> chunks = V2EntityCodec.encodeFramesChunked(spawnUnits, withOversized, comp, 1280);
            int totalUnits = 0, totalFallbacks = 0, maxMultiChunk = 0, soloOversizedCount = 0;
            for(byte[] chunk : chunks){
                DecodedFrame df = V2EntityCodec.decodeFrame(chunk);
                totalUnits += df.units.size();
                totalFallbacks += df.fallbacks.size();
                boolean isSoloOversized = (df.units.isEmpty() && df.fallbacks.size() == 1 && chunk.length > 1280);
                if(isSoloOversized){
                    if(chunk.length > V2EntityCodec.MAX_SOLO_FALLBACK_FRAME_BYTES){
                        throw new AssertionError("Solo oversized exceeded 16000B: " + chunk.length);
                    }
                    soloOversizedCount++;
                }else{
                    if(chunk.length > 1280){
                        throw new AssertionError("Multi-item chunk exceeded 1280B MTU: " + chunk.length);
                    }
                    maxMultiChunk = Math.max(maxMultiChunk, chunk.length);
                }
            }
            if(totalUnits != N || totalFallbacks != withOversized.size() || soloOversizedCount != 1){
                throw new AssertionError("Chunked reassembly mismatch: units=" + totalUnits + " fb=" + totalFallbacks + " solo=" + soloOversizedCount);
            }
            System.out.printf("[PASS] P0-2 1-MTU Chunking (compressInner=%-5s): %d chunks, maxMultiChunk=%d B <= 1280 B, soloOversized=%d%n",
                comp, chunks.size(), maxMultiChunk, soloOversizedCount);
        }

        // =====================================================================
        // 3. P0-3: UDP Drop Recovery via BIT_FULL_SPAWN | BIT_ABS_POS Keyframe
        // =====================================================================
        UnitRecord drifted = new UnitRecord();
        drifted.uid = 7777;
        drifted.dirtyMask = V2EntityCodec.BIT_FULL_SPAWN | V2EntityCodec.BIT_ABS_POS | V2EntityCodec.BIT_POS | V2EntityCodec.BIT_VEL | V2EntityCodec.BIT_ROT;
        drifted.classId = 2; drifted.typeId = 5; drifted.teamId = 1;
        drifted.baseX = 100f; drifted.baseY = 100f; // stale base ignored because BIT_ABS_POS is set!
        drifted.x = 1234.6f; drifted.y = 567.3f;
        drifted.vx = -2.75f; drifted.vy = 1.5f;
        drifted.rotation = 273.4f;

        byte[] kfWire = V2EntityCodec.encodeFrame(List.of(drifted), List.of(), false);
        DecodedFrame decKf = V2EntityCodec.decodeFrame(kfWire);
        UnitRecord recKf = decKf.units.get(0);
        if((recKf.dirtyMask & V2EntityCodec.BIT_ABS_POS) == 0){
            throw new AssertionError("BIT_ABS_POS lost on wire");
        }
        float kfPosErr = Math.max(Math.abs(drifted.x - recKf.x), Math.abs(drifted.y - recKf.y));
        float kfVelErr = Math.max(Math.abs(drifted.vx - recKf.vx), Math.abs(drifted.vy - recKf.vy));
        if(kfPosErr > 0.125f || kfVelErr > 0.0625f){
            throw new AssertionError("Absolute keyframe recovery error pos=" + kfPosErr + " vel=" + kfVelErr);
        }
        System.out.printf("[PASS] P0-3 Absolute Keyframe Self-Heal: posErr=%.4f px, velErr=%.4f (ignores stale base)%n", kfPosErr, kfVelErr);

        // =====================================================================
        // 4. P0-4 & P2-2: Malicious / Truncated Fuzzing (0 OOM, 0 AIOOBE)
        // =====================================================================
        byte[] sampleValid = V2EntityCodec.encodeFrame(spawnUnits.subList(0, 20), fallbacks.subList(0, 2), false);

        // 4a. Every prefix truncation of a valid frame
        for(int cut = 0; cut < sampleValid.length; cut++){
            byte[] truncated = Arrays.copyOf(sampleValid, cut);
            try{
                V2EntityCodec.decodeFrame(truncated);
            }catch(IllegalArgumentException expected){
                // controlled rejection
            }catch(OutOfMemoryError | ArrayIndexOutOfBoundsException fatal){
                throw new AssertionError("Fatal crash on truncation cut=" + cut, fatal);
            }
        }

        // 4b. Crafted OOM-bomb payloads (huge uncompressedLen, huge uCount, huge mCount, huge fbLen)
        byte[][] bombs = new byte[][]{
            new byte[]{V2EntityCodec.MAGIC, 0, (byte)0xFF, (byte)0xFF, (byte)0xFF, (byte)0x7F}, // huge uncompressedLen
            new byte[]{V2EntityCodec.MAGIC, 0, 10, (byte)0xFF, (byte)0xFF, (byte)0xFF, (byte)0x7F, 0, 0, 0, 0, 0, 0}, // huge uCount
            new byte[]{V2EntityCodec.MAGIC, 0, 10, 0, (byte)0xFF, (byte)0xFF, (byte)0xFF, (byte)0x7F, 0, 0, 0, 0, 0}, // huge fCount
            new byte[]{V2EntityCodec.MAGIC, 0, 14, 0, 1, 0, 0, 0, 1, 1, (byte)0xFF, (byte)0xFF, (byte)0xFF, (byte)0x7F, 0, 0, 0}, // huge fbLen
            new byte[]{V2EventBatcher.MAGIC, 0, (byte)0xFF, (byte)0xFF, (byte)0xFF, (byte)0x7F} // huge event len
        };
        for(int b = 0; b < bombs.length; b++){
            try{
                if(bombs[b][0] == V2EntityCodec.MAGIC){
                    V2EntityCodec.decodeFrame(bombs[b]);
                    throw new AssertionError("Bomb " + b + " should have been rejected");
                }else{
                    V2EventBatcher.decodeAndDispatch(bombs[b]);
                }
            }catch(IllegalArgumentException expected){
                // controlled rejection
            }catch(OutOfMemoryError | ArrayIndexOutOfBoundsException fatal){
                throw new AssertionError("Fatal crash on crafted bomb " + b, fatal);
            }
        }

        // 4c. 2,000 random mutated byte streams against both V2EntityCodec and V2EventBatcher
        for(int iter = 0; iter < 2000; iter++){
            int len = rng.nextInt(128);
            byte[] fuzz = new byte[len];
            rng.nextBytes(fuzz);
            if(len > 0){
                fuzz[0] = (iter % 2 == 0) ? V2EntityCodec.MAGIC : V2EventBatcher.MAGIC;
            }
            try{
                if(iter % 2 == 0){
                    V2EntityCodec.decodeFrame(fuzz);
                }else{
                    V2EventBatcher.decodeAndDispatch(fuzz);
                }
            }catch(IllegalArgumentException expected){
                // controlled rejection
            }catch(OutOfMemoryError | ArrayIndexOutOfBoundsException fatal){
                throw new AssertionError("Fatal crash on fuzz iter=" + iter, fatal);
            }
        }
        System.out.printf("[PASS] P0-4 & P2-2 Malicious/Truncated Fuzzing (%d prefix cuts + %d OOM bombs + 2000 random streams: 0 OOM, 0 AIOOBE)%n",
            sampleValid.length, bombs.length);

        System.out.println("ALL HARDENED V2 UNIFIED PROTOCOL TESTS PASSED!");
    }
}
