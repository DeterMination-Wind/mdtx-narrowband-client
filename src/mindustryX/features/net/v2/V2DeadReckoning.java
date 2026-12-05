package mindustryX.features.net.v2;

import arc.math.Angles;
import arc.math.Mathf;
import arc.struct.IntMap;
import arc.struct.IntSeq;
import mindustry.ai.types.CommandAI;
import mindustry.ai.types.LogicAI;
import mindustry.entities.units.BuildPlan;
import mindustry.entities.units.UnitController;
import mindustry.entities.units.WeaponMount;
import mindustry.gen.Groups;
import mindustry.gen.Payloadc;
import mindustry.gen.Player;
import mindustry.gen.Unit;
import mindustry.net.NetConnection;

/**
 * V2 Dead Reckoning predictor (server-side per-connection shadow state, AOI tiering,
 * 2-cycle spawn repeat, 5s absolute keyframe self-healing, full gameplay field fallback detection)
 * and smooth convergence applier with periodic clientLastBase cleanup.
 */
public final class V2DeadReckoning{
    public static final float VEL_THRESHOLD = 0.15f;
    public static final float ROT_THRESHOLD_DEG = 2.0f;
    public static final float SNAP_DISTANCE_PX = 48.0f;
    public static final int ROLLING_VERIFY_MOD = 12; // ~4.8s at 2.5 Hz

    private V2DeadReckoning(){
    }

    /** Server-side shadow state of what the V2 client is predicted to currently see. */
    public static final class ShadowState{
        public int uid;
        public boolean spawned;
        /** P0-3: repeat BIT_FULL_SPAWN|BIT_ABS_POS for 2 consecutive cycles on spawn or FoW reveal. */
        public int spawnRepeatsLeft = 2;
        public float x, y;
        public float vx, vy;
        public float rotation;
        public float aimX, aimY;
        public float health, shield;
        public int discreteHash;
        /** P1-1: full extended gameplay hash (controller, team, stack, mineTile, plans, statuses, abilities, payloads, elevation, flag, dead). */
        public int extendedHash;
        public boolean hasExtendedHash;
        public long lastSentMs;
        public int lastSeenTick;
    }

    /** Result code for evaluateUnit(). */
    public static final int EVAL_SKIP = 0;
    public static final int EVAL_V2_RECORD = 1;
    public static final int EVAL_FALLBACK_NATIVE = 2;

    /** Per-connection shadow predictor with AOI tiering & absolute-keyframe self-healing. */
    public static final class ConnectionPredictor{
        public final IntMap<ShadowState> shadows = new IntMap<>(128);
        private final IntSeq pruneIds = new IntSeq(64);

        public void clear(){
            shadows.clear();
            pruneIds.clear();
        }

        /**
         * Computes AOI tier for a unit relative to connection viewport:
         * Tier 0 = inside viewport (+150px margin) -> every tick
         * Tier 1 = within 2.5x viewport -> every 2 ticks
         * Tier 2 = far outside viewport -> every 4 ticks
         */
        public int computeAoiTier(NetConnection con, float ux, float uy){
            if(con == null || con.viewWidth <= 0f || con.viewHeight <= 0f) return 0;
            float dx = Math.abs(ux - con.viewX);
            float dy = Math.abs(uy - con.viewY);
            float halfW = con.viewWidth * 0.5f + 150f;
            float halfH = con.viewHeight * 0.5f + 150f;
            if(dx <= halfW && dy <= halfH) return 0;
            if(dx <= halfW * 2.5f && dy <= halfH * 2.5f) return 1;
            return 2;
        }

        /**
         * Evaluates a unit for this sync tick:
         * - Returns EVAL_FALLBACK_NATIVE if extended gameplay fields (plans/payloads/mineTile/controller/team/stack/statuses/flag/dead)
         *   changed or are actively engaged, so native writeSync/readSync preserves 100% gameplay fidelity (P1-1).
         * - Returns EVAL_V2_RECORD and populates outRec if a V2 compact record (spawn, absolute keyframe, or delta) is needed.
         * - Returns EVAL_SKIP if dead-reckoning prediction is within tolerance.
         */
        public int evaluateUnit(
            Unit unit, NetConnection con, long nowMs, int syncTick, float posThresholdPx,
            boolean forceReveal, V2EntityCodec.UnitRecord outRec){

            int uid = unit.id();
            ShadowState s = shadows.get(uid);
            boolean isNew = (s == null || !s.spawned);

            if(s == null){
                s = new ShadowState();
                s.uid = uid;
                s.spawnRepeatsLeft = 2;
                shadows.put(uid, s);
            }
            s.lastSeenTick = syncTick;

            // P0-1: FoW Hidden -> Visible edge forces 2-cycle full spawn + absolute keyframe
            if(forceReveal){
                s.spawnRepeatsLeft = Math.max(s.spawnRepeatsLeft, 2);
            }

            // P1-1: Extended gameplay field check -> route to native FallbackRecord when active or changed
            int extHash = computeExtendedGameplayHash(unit);
            boolean activeSpecialGameplay = hasActiveExtendedGameplay(unit);
            boolean extChanged = s.hasExtendedHash && (extHash != s.extendedHash);
            if(activeSpecialGameplay || extChanged){
                s.extendedHash = extHash;
                s.hasExtendedHash = true;
                s.spawned = true;
                s.spawnRepeatsLeft = 0;
                s.x = unit.x;
                s.y = unit.y;
                s.vx = unit.vel.x;
                s.vy = unit.vel.y;
                s.rotation = Mathf.mod(unit.rotation, 360f);
                s.aimX = unit.aimX;
                s.aimY = unit.aimY;
                s.health = unit.health;
                s.shield = unit.shield;
                s.lastSentMs = nowMs;
                return EVAL_FALLBACK_NATIVE;
            }
            s.extendedHash = extHash;
            s.hasExtendedHash = true;

            boolean forceSpawnKeyframe = isNew || s.spawnRepeatsLeft > 0;

            int tier = computeAoiTier(con, unit.x, unit.y);
            if(!forceSpawnKeyframe){
                if(tier == 1 && ((syncTick + uid) & 1) != 0) return EVAL_SKIP;
                if(tier == 2 && ((syncTick + uid) & 3) != 0) return EVAL_SKIP;
            }

            float vx = unit.vel.x;
            float vy = unit.vel.y;
            float rot = Mathf.mod(unit.rotation, 360f);
            float aimX = unit.aimX;
            float aimY = unit.aimY;
            float hp = unit.health;
            float shield = unit.shield;

            boolean sharedAim = isSharedAim(unit, aimX, aimY);
            int dHash = computeDiscreteHash(unit, sharedAim);
            boolean rollingVerify = !forceSpawnKeyframe && (((uid + syncTick) % ROLLING_VERIFY_MOD) == 0);

            int mask = 0;
            boolean useAbsolute;

            if(forceSpawnKeyframe || rollingVerify){
                // P0-3: Both initial 2-cycle spawn AND 5s rolling verification emit BIT_FULL_SPAWN | BIT_ABS_POS
                // so any lost UDP spawn or delta frame 100% self-heals without permanent ghosting or drift!
                useAbsolute = true;
                mask = V2EntityCodec.BIT_FULL_SPAWN
                     | V2EntityCodec.BIT_ABS_POS
                     | V2EntityCodec.BIT_POS
                     | V2EntityCodec.BIT_VEL
                     | V2EntityCodec.BIT_ROT
                     | V2EntityCodec.BIT_FLAGS
                     | V2EntityCodec.BIT_AIM
                     | V2EntityCodec.BIT_HEALTH;
                if(unit.mounts != null && unit.mounts.length > 0){
                    mask |= V2EntityCodec.BIT_MOUNTS;
                }
            }else{
                useAbsolute = false;
                float dtFrames = Math.max(0f, Math.min((nowMs - s.lastSentMs) * 0.06f, 300f));
                float predX = s.x + s.vx * dtFrames;
                float predY = s.y + s.vy * dtFrames;

                float posErr = Mathf.dst(unit.x, unit.y, predX, predY);
                float velErr = Mathf.dst(vx, vy, s.vx, s.vy);
                float rotErr = Angles.angleDist(rot, s.rotation);

                if(posErr > posThresholdPx) mask |= V2EntityCodec.BIT_POS;
                if(velErr > VEL_THRESHOLD) mask |= V2EntityCodec.BIT_VEL;
                if(rotErr > ROT_THRESHOLD_DEG) mask |= V2EntityCodec.BIT_ROT;
                if(dHash != s.discreteHash) mask |= V2EntityCodec.BIT_FLAGS;
                if(Mathf.dst(aimX, aimY, s.aimX, s.aimY) > 2.0f) mask |= V2EntityCodec.BIT_AIM;
                if(Math.abs(hp - s.health) >= 0.5f || Math.abs(shield - s.shield) >= 0.5f){
                    mask |= V2EntityCodec.BIT_HEALTH;
                }
                if((mask & (V2EntityCodec.BIT_FLAGS | V2EntityCodec.BIT_AIM)) != 0 && unit.mounts != null && unit.mounts.length > 0){
                    mask |= V2EntityCodec.BIT_MOUNTS;
                }
            }

            if(mask == 0) return EVAL_SKIP;

            outRec.uid = uid;
            outRec.dirtyMask = mask;
            outRec.classId = unit.classId();
            outRec.typeId = unit.type != null ? unit.type.id : 0;
            outRec.teamId = unit.team != null ? unit.team.id : 0;

            outRec.isShooting = unit.isShooting();
            outRec.updateBuilding = unit.updateBuilding();
            outRec.spawnedByCore = unit.spawnedByCore();
            outRec.sharedAim = sharedAim;

            outRec.x = unit.x;
            outRec.y = unit.y;
            outRec.vx = vx;
            outRec.vy = vy;
            if(useAbsolute){
                outRec.baseX = 0f;
                outRec.baseY = 0f;
                outRec.baseVx = 0f;
                outRec.baseVy = 0f;
            }else{
                outRec.baseX = s.x;
                outRec.baseY = s.y;
                outRec.baseVx = s.vx;
                outRec.baseVy = s.vy;
            }

            outRec.rotation = rot;
            outRec.aimX = aimX;
            outRec.aimY = aimY;
            outRec.health = hp;
            outRec.shield = shield;

            if((mask & V2EntityCodec.BIT_MOUNTS) != 0 && unit.mounts != null){
                int mlen = Math.min(unit.mounts.length, V2EntityCodec.MAX_MOUNTS_PER_UNIT);
                outRec.mountCount = mlen;
                outRec.mountShoot = new boolean[mlen];
                outRec.mountRotate = new boolean[mlen];
                if(!sharedAim){
                    outRec.mountAimX = new float[mlen];
                    outRec.mountAimY = new float[mlen];
                }else{
                    outRec.mountAimX = null;
                    outRec.mountAimY = null;
                }
                for(int i = 0; i < mlen; i++){
                    WeaponMount wm = unit.mounts[i];
                    outRec.mountShoot[i] = wm.shoot;
                    outRec.mountRotate[i] = wm.rotate;
                    if(!sharedAim){
                        outRec.mountAimX[i] = wm.aimX;
                        outRec.mountAimY[i] = wm.aimY;
                    }
                }
            }

            // Update shadow state to exact quantized values reconstructed by client
            s.spawned = true;
            if(s.spawnRepeatsLeft > 0){
                s.spawnRepeatsLeft--;
            }
            if((mask & V2EntityCodec.BIT_POS) != 0){
                s.x = V2EntityCodec.reconstructPos(outRec.baseX, unit.x);
                s.y = V2EntityCodec.reconstructPos(outRec.baseY, unit.y);
            }
            if((mask & V2EntityCodec.BIT_VEL) != 0){
                s.vx = V2EntityCodec.reconstructVel(outRec.baseVx, vx);
                s.vy = V2EntityCodec.reconstructVel(outRec.baseVy, vy);
            }
            if((mask & V2EntityCodec.BIT_ROT) != 0){
                s.rotation = V2EntityCodec.reconstructAngle(rot);
            }
            if((mask & V2EntityCodec.BIT_AIM) != 0){
                s.aimX = aimX;
                s.aimY = aimY;
            }
            if((mask & V2EntityCodec.BIT_HEALTH) != 0){
                s.health = hp;
                s.shield = shield;
            }
            s.discreteHash = dHash;
            s.lastSentMs = nowMs;

            return EVAL_V2_RECORD;
        }

        public void pruneStale(int currentSyncTick){
            if((currentSyncTick & 15) != 0) return;
            pruneIds.clear();
            for(IntMap.Entry<ShadowState> entry : shadows.entries()){
                if(currentSyncTick - entry.value.lastSeenTick > 8){
                    pruneIds.add(entry.key);
                }
            }
            for(int i = 0; i < pruneIds.size; i++){
                shadows.remove(pruneIds.get(i));
            }
        }
    }

    /** Returns true when a unit has active build plans, mining, payloads, or player control requiring native writeSync. */
    private static boolean hasActiveExtendedGameplay(Unit u){
        if(u.isPlayer()) return true;
        if(u.mineTile() != null) return true;
        if(u.plans() != null && !u.plans().isEmpty()) return true;
        if(u instanceof Payloadc p && p.payloads() != null && !p.payloads().isEmpty()) return true;
        return false;
    }

    /** P1-1: Full extended gameplay hash covering controller, team, stack, mineTile, plans, statuses, abilities, payloads, elevation, flag, dead. */
    private static int computeExtendedGameplayHash(Unit u){
        int h = 17;
        h = 31 * h + (u.team != null ? u.team.id : 0);
        h = 31 * h + (u.dead ? 1 : 0);
        h = 31 * h + Float.floatToRawIntBits(u.elevation);
        long flagBits = Double.doubleToRawLongBits(u.flag);
        h = 31 * h + (int)(flagBits ^ (flagBits >>> 32));

        // Controller (Player / CommandAI / LogicAI / other)
        UnitController ctrl = u.controller();
        if(ctrl != null){
            h = 31 * h + ctrl.getClass().hashCode();
            if(ctrl instanceof Player p){
                h = 31 * h + p.id();
            }else if(ctrl instanceof CommandAI cai){
                h = 31 * h + (cai.targetPos != null ? (Math.round(cai.targetPos.x) * 73856093 ^ Math.round(cai.targetPos.y) * 19349663) : 0);
                h = 31 * h + (cai.attackTarget != null ? cai.attackTarget.id() : 0);
                h = 31 * h + (cai.command != null ? cai.command.id : 0);
                h = 31 * h + (cai.stances != null ? cai.stances.hashCode() : 0);
            }else if(ctrl instanceof LogicAI lai){
                h = 31 * h + (lai.controller != null ? lai.controller.id() : 0);
                h = 31 * h + (lai.control != null ? lai.control.ordinal() : 0);
            }
        }

        // Stack & mineTile
        if(u.stack != null){
            h = 31 * h + (u.stack.item != null ? u.stack.item.id : -1);
            h = 31 * h + u.stack.amount;
        }
        h = 31 * h + (u.mineTile() != null ? u.mineTile().pos() : -1);

        // Plans
        if(u.plans() != null){
            int psz = u.plans().size;
            h = 31 * h + psz;
            if(psz > 0){
                BuildPlan fp = u.plans().first();
                if(fp != null){
                    h = 31 * h + fp.x * 31 + fp.y + (fp.breaking ? 1 : 0);
                }
            }
        }

        // Payloads
        if(u instanceof Payloadc p && p.payloads() != null){
            h = 31 * h + p.payloads().size;
        }

        // Statuses & abilities
        h = 31 * h + (u.abilities != null ? u.abilities.length : 0);
        h = 31 * h + (u.statusBits() != null ? u.statusBits().hashCode() : 0);
        return h;
    }

    public static boolean isSharedAim(Unit unit, float aimX, float aimY){
        WeaponMount[] mounts = unit.mounts;
        if(mounts == null || mounts.length == 0) return true;
        for(WeaponMount wm : mounts){
            if(Mathf.dst(wm.aimX, wm.aimY, aimX, aimY) > 2.5f){
                return false;
            }
        }
        return true;
    }

    private static int computeDiscreteHash(Unit unit, boolean sharedAim){
        int h = (unit.isShooting() ? 1 : 0)
              | (unit.updateBuilding() ? 2 : 0)
              | (unit.spawnedByCore() ? 4 : 0)
              | (sharedAim ? 8 : 0);
        if(unit.mounts != null){
            int mBits = 0;
            int lim = Math.min(unit.mounts.length, 12);
            for(int i = 0; i < lim; i++){
                if(unit.mounts[i].shoot) mBits |= (1 << (i * 2));
                if(unit.mounts[i].rotate) mBits |= (1 << (i * 2 + 1));
            }
            h ^= (mBits << 4);
        }
        return h;
    }

    // =========================================================================
    // Client-side Smooth Convergence Applier + Periodic Leak Cleanup (P1-2)
    // =========================================================================

    private static final IntMap<float[]> clientLastBase = new IntMap<>(128);
    private static final IntSeq clientPruneIds = new IntSeq(64);
    private static int clientApplyCounter = 0;

    public static void resetClientState(){
        clientLastBase.clear();
        clientPruneIds.clear();
        clientApplyCounter = 0;
    }

    /**
     * Applies a decoded V2 UnitRecord to a client-side Unit with smooth dead-reckoning convergence.
     * Supports both relative delta records and absolute BIT_ABS_POS/BIT_FULL_SPAWN keyframes (P0-3).
     * Always skips player-controlled local units (unit.isLocal()).
     */
    public static void applyToUnit(Unit unit, V2EntityCodec.UnitRecord rec){
        if(unit == null || unit.isLocal()) return;

        // P1-2: Periodic cleanup of dead/removed entries every 64 applies to prevent long-match memory leak
        if((++clientApplyCounter & 63) == 0 && Groups.sync != null && clientLastBase.size > 0){
            clientPruneIds.clear();
            for(IntMap.Entry<float[]> e : clientLastBase.entries()){
                if(Groups.sync.getByID(e.key) == null){
                    clientPruneIds.add(e.key);
                }
            }
            for(int i = 0; i < clientPruneIds.size; i++){
                clientLastBase.remove(clientPruneIds.get(i));
            }
        }

        float[] base = clientLastBase.get(rec.uid);
        if(base == null){
            base = new float[]{unit.x, unit.y, unit.vel.x, unit.vel.y};
            clientLastBase.put(rec.uid, base);
        }

        int mask = rec.dirtyMask;
        boolean isAbs = (mask & (V2EntityCodec.BIT_FULL_SPAWN | V2EntityCodec.BIT_ABS_POS)) != 0;

        if((mask & V2EntityCodec.BIT_POS) != 0){
            float targetX = isAbs ? rec.x : (base[0] + rec.x);
            float targetY = isAbs ? rec.y : (base[1] + rec.y);
            base[0] = targetX;
            base[1] = targetY;

            float dist = Mathf.dst(unit.x, unit.y, targetX, targetY);
            if(isAbs && dist >= SNAP_DISTANCE_PX){
                unit.set(targetX, targetY);
            }else if(dist >= SNAP_DISTANCE_PX){
                unit.set(targetX, targetY);
            }else{
                unit.x = Mathf.lerp(unit.x, targetX, 0.45f);
                unit.y = Mathf.lerp(unit.y, targetY, 0.45f);
            }
        }

        if((mask & V2EntityCodec.BIT_VEL) != 0){
            float targetVx = isAbs ? rec.vx : (base[2] + rec.vx);
            float targetVy = isAbs ? rec.vy : (base[3] + rec.vy);
            base[2] = targetVx;
            base[3] = targetVy;
            unit.vel.set(targetVx, targetVy);
        }

        if((mask & V2EntityCodec.BIT_ROT) != 0){
            if(isAbs){
                unit.rotation = rec.rotation;
            }else{
                unit.rotation = Angles.moveToward(unit.rotation, rec.rotation, 45f);
            }
        }

        if((mask & V2EntityCodec.BIT_FLAGS) != 0){
            unit.isShooting(rec.isShooting);
            unit.updateBuilding(rec.updateBuilding);
            unit.spawnedByCore(rec.spawnedByCore);
        }

        if((mask & V2EntityCodec.BIT_AIM) != 0){
            unit.aimX = base[0] + rec.aimX;
            unit.aimY = base[1] + rec.aimY;
        }

        if((mask & V2EntityCodec.BIT_HEALTH) != 0){
            unit.health = rec.health;
            unit.shield = rec.shield;
        }

        if((mask & V2EntityCodec.BIT_MOUNTS) != 0 && unit.mounts != null && rec.mountCount > 0){
            int mlen = Math.min(unit.mounts.length, rec.mountCount);
            for(int i = 0; i < mlen; i++){
                WeaponMount wm = unit.mounts[i];
                if(rec.mountShoot != null && i < rec.mountShoot.length) wm.shoot = rec.mountShoot[i];
                if(rec.mountRotate != null && i < rec.mountRotate.length) wm.rotate = rec.mountRotate[i];
                if(rec.sharedAim){
                    wm.aimX = unit.aimX;
                    wm.aimY = unit.aimY;
                }else if(rec.mountAimX != null && i < rec.mountAimX.length){
                    wm.aimX = base[0] + rec.mountAimX[i];
                    wm.aimY = base[1] + rec.mountAimY[i];
                }
            }
        }
    }
}
