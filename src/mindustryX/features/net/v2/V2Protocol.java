package mindustryX.features.net.v2;

import arc.Events;
import arc.struct.IntIntMap;
import arc.struct.IntSet;
import arc.util.Log;
import arc.util.Nullable;
import arc.util.Reflect;
import arc.util.Time;
import mindustry.Vars;
import mindustry.core.NetClient;
import mindustry.core.NetServer;
import mindustry.game.EventType;
import mindustry.game.Team;
import mindustry.gen.Call;
import mindustry.gen.Groups;
import mindustry.gen.Player;
import mindustry.net.Administration;
import mindustry.net.NetConnection;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * V2 Client-Mod Collaborative Protocol (D1 pure-Java profile, hardened for public servers).
 * Seamlessly coexists with M1 server-side optimizers (EntitySyncOptimizer, PlanPreviewOptimizer,
 * StateSnapshotOptimizer, BlockSyncOptimizer) and C++20 native liblz4 HC.
 * Never calls Net.registerPacket, guaranteeing 100% mixed-server compatibility with vanilla v160.8 clients.
 */
public final class V2Protocol{
    public static final int PROTOCOL_VERSION = 1;

    public static final String HELLO_TYPE = "v2:hello";
    public static final String ACK_TYPE = "v2:ack";
    public static final String SNAPSHOT_CHANNEL = "v";
    public static final String EVENT_CHANNEL = "e";

    public static final String DEFAULT_CAPS = "delta,soa,quant,dr,batch";
    public static final long KEEPALIVE_INTERVAL_MS = 3000L;
    public static final int MAX_V2_UDP_WIRE_BYTES = 1280;

    public static final Administration.Config v2ProtocolEnabled = new Administration.Config(
        "v2ProtocolEnabled",
        "Enable V2 compact collaborative protocol for V2-capable clients (mixed-server compatible).",
        true
    );

    public static final Administration.Config v2DeadReckoningThreshold = new Administration.Config(
        "v2DeadReckoningThreshold",
        "Dead-reckoning position error threshold in pixels before emitting a V2 delta update.",
        "1.2"
    );

    public static final Administration.Config v2BaseSyncIntervalMs = new Administration.Config(
        "v2BaseSyncIntervalMs",
        "Base V2 entity snapshot sync interval in milliseconds (default 400ms = 2.5 Hz).",
        400
    );

    private static boolean serverInitialized = false;
    private static boolean clientInitialized = false;
    private static volatile boolean clientV2Active = false;

    // Patch-free: vanilla NetConnection has no v2State field, so per-connection state lives here.
    // WeakHashMap keeps no strong reference to disconnected connections.
    private static final Map<NetConnection, ConnectionState> serverStates =
        Collections.synchronizedMap(new WeakHashMap<>());

    private V2Protocol(){
    }

    public static float getDeadReckoningThreshold(){
        try{
            float v = Float.parseFloat(v2DeadReckoningThreshold.string().trim());
            return !Float.isNaN(v) && !Float.isInfinite(v) && v >= 0f ? v : 1.2f;
        }catch(Throwable ignored){
            return 1.2f;
        }
    }

    public static int getBaseSyncIntervalMs(){
        try{
            int v = v2BaseSyncIntervalMs.num();
            return Math.max(50, Math.min(v, 2000));
        }catch(Throwable ignored){
            return 400;
        }
    }

    public static boolean isEnabled(){
        try{
            return v2ProtocolEnabled.bool();
        }catch(Throwable ignored){
            return true;
        }
    }

    /** Per-connection V2 state, held in V2Protocol's own map (vanilla NetConnection has no such field). */
    public static final class ConnectionState{
        public boolean active = false;
        public int negotiatedVersion = 0;
        public boolean capDelta = false;
        public boolean capSoa = false;
        public boolean capQuant = false;
        public boolean capDr = false;
        public boolean capBatch = false;

        public long lastSyncMs = 0L;
        public long lastSentFrameMs = 0L;
        public int syncTick = 0;

        // P0-1: Per-connection FoW visibility tracking & hidden retry state
        public final IntSet fogVisibleUnitIds = new IntSet(128);
        public final IntIntMap fogHiddenRetries = new IntIntMap(64);
        public @Nullable Team lastTeam = null;
        public int fogSwitchHiddenRetries = 0;

        // P1-3: Dirty-hash cache for static fallback entities (e.g., WorldLabel)
        public final IntIntMap staticFallbackHashes = new IntIntMap(64);

        public final V2DeadReckoning.ConnectionPredictor predictor = new V2DeadReckoning.ConnectionPredictor();
        public final V2EventBatcher.ClientEventQueue eventQueue = new V2EventBatcher.ClientEventQueue();

        public void reset(){
            lastSyncMs = 0L;
            lastSentFrameMs = 0L;
            syncTick = 0;
            fogVisibleUnitIds.clear();
            fogHiddenRetries.clear();
            lastTeam = null;
            fogSwitchHiddenRetries = 0;
            staticFallbackHashes.clear();
            predictor.clear();
            eventQueue.clear();
        }
    }

    // =========================================================================
    // Server Lifecycle & Handshake
    // =========================================================================

    public static void initServer(NetServer server){
        if(serverInitialized) return;
        serverInitialized = true;

        if(server != null){
            server.addPacketHandler(HELLO_TYPE, V2Protocol::handleServerHello);
        }

        Events.on(EventType.WorldLoadEvent.class, e -> resetAllServerConnections());
        Events.on(EventType.ResetEvent.class, e -> resetAllServerConnections());
    }

    public static void handleServerHello(Player player, String payload){
        if(!isEnabled() || player == null || player.con == null || !player.con.isConnected() || payload == null) return;

        int ver = parseVersion(payload);
        if(ver < PROTOCOL_VERSION){
            return;
        }

        ConnectionState st = getOrCreateState(player.con);
        st.reset();
        st.active = true;
        st.negotiatedVersion = PROTOCOL_VERSION;
        st.capDelta = payload.contains("delta");
        st.capSoa = payload.contains("soa");
        st.capQuant = payload.contains("quant");
        st.capDr = payload.contains("dr");
        st.capBatch = payload.contains("batch");
        st.lastSentFrameMs = Time.millis();
        st.lastTeam = player.team();

        String ack = "ver=" + PROTOCOL_VERSION + ",mode=d1,caps=" + DEFAULT_CAPS;
        Call.clientPacketReliable(player.con, ACK_TYPE, ack);
        Log.debug("[V2] Activated V2 protocol for @ (@)", player.plainName(), player.con.address);
    }

    public static boolean isV2Active(@Nullable NetConnection con){
        ConnectionState st = getState(con);
        return isEnabled() && st != null && st.active;
    }

    public static @Nullable ConnectionState getState(@Nullable NetConnection con){
        if(con == null) return null;
        ConnectionState st = serverStates.get(con);
        return st != null && st.active ? st : null;
    }

    private static ConnectionState getOrCreateState(NetConnection con){
        ConnectionState st = serverStates.get(con);
        if(st == null){
            st = new ConnectionState();
            serverStates.put(con, st);
        }
        return st;
    }

    public static void resetConnection(@Nullable NetConnection con){
        if(con == null) return;
        ConnectionState st = serverStates.get(con);
        if(st != null){
            st.reset();
        }
    }

    public static void clearConnection(@Nullable NetConnection con){
        if(con == null) return;
        ConnectionState st = serverStates.get(con);
        if(st != null){
            st.active = false;
            st.reset();
        }
        serverStates.remove(con);
    }

    public static void resetAllServerConnections(){
        if(Groups.player == null) return;
        for(Player p : Groups.player){
            if(p != null && p.con != null){
                resetConnection(p.con);
            }
        }
    }

    /**
     * Syncs all V2-negotiated connections with 1-MTU chunked V2 frames over channel "v"
     * and batched events over channel "e".
     * Uses compressInner=false so ArcNetProvider's C++20 native liblz4 HC compresses once with zero double-LZ4 waste.
     */
    public static void syncV2Connections(){
        if(!isEnabled() || Groups.player == null) return;

        long now = Time.millis();
        int baseInterval = getBaseSyncIntervalMs();
        float drThreshold = getDeadReckoningThreshold();

        for(Player player : Groups.player){
            // P1-3: strict isConnected() guard
            if(player == null || player.isLocal() || player.con == null
                || !player.con.hasConnected || !player.con.isConnected()) continue;
            // Patch-free: state map lookup replaces the patched NetConnection.v2State field.
            ConnectionState st = getState(player.con);
            if(st == null || !st.active) continue;

            if(now - st.lastSyncMs < baseInterval) continue;
            st.lastSyncMs = now;
            st.syncTick++;

            try{
                boolean needKeepalive = (now - st.lastSentFrameMs) >= KEEPALIVE_INTERVAL_MS;
                // P0-2: returns 1-MTU chunked frames (<= 1280B); P2-1: compressInner=false to avoid double LZ4
                List<byte[]> frames = V2EntityCodec.encodeSnapshotsForConnection(
                    player, st, now, drThreshold, needKeepalive, false, MAX_V2_UDP_WIRE_BYTES);
                if(frames != null && !frames.isEmpty()){
                    st.lastSentFrameMs = now;
                    for(int i = 0; i < frames.size(); i++){
                        Call.clientBinaryPacketUnreliable(player.con, SNAPSHOT_CHANNEL, frames.get(i));
                    }
                }

                if(st.capBatch){
                    V2EventBatcher.flushToConnection(player.con, st);
                }
            }catch(Throwable t){
                Log.err("[V2] Failed to sync V2 connection for " + player.con.address + ", disabling V2 for this client.", t);
                clearConnection(player.con);
            }
        }
    }

    // =========================================================================
    // Client Lifecycle & Handshake
    // =========================================================================

    public static void initClient(NetClient client){
        if(clientInitialized) return;
        clientInitialized = true;

        if(client != null){
            client.addPacketHandler(ACK_TYPE, V2Protocol::handleClientAck);
            client.addBinaryPacketHandler(SNAPSHOT_CHANNEL, V2Protocol::handleClientSnapshot);
            client.addBinaryPacketHandler(EVENT_CHANNEL, V2Protocol::handleClientEvents);
        }
    }

    public static void sendHelloFromClient(){
        if(!isEnabled()) return;
        clientV2Active = false;
        V2DeadReckoning.resetClientState();
        Call.serverPacketReliable(HELLO_TYPE, "ver=" + PROTOCOL_VERSION + ",caps=" + DEFAULT_CAPS);
    }

    public static void onClientReset(){
        clientV2Active = false;
        V2DeadReckoning.resetClientState();
    }

    public static boolean isClientV2Active(){
        return clientV2Active;
    }

    private static void handleClientAck(String payload){
        if(payload != null && parseVersion(payload) >= PROTOCOL_VERSION){
            clientV2Active = true;
            Log.debug("[V2] Server acknowledged V2 protocol: @", payload);
        }
    }

    private static void handleClientSnapshot(byte[] payload){
        touchSnapshotKeepalive();
        if(payload == null || payload.length == 0) return;
        try{
            V2EntityCodec.decodeAndApply(payload);
        }catch(Throwable t){
            Log.err("[V2] Error decoding V2 snapshot frame", t);
        }
    }

    /**
     * Patch-free keepalive: vanilla NetClient.lastSnapshotTimestamp is private, so set it reflectively.
     * Equivalent to the patched NetClient.touchSnapshotTimestamp() helper.
     */
    private static void touchSnapshotKeepalive(){
        NetClient client = Vars.netClient;
        if(client == null) return;
        try{
            Reflect.set(client, "lastSnapshotTimestamp", Time.millis());
        }catch(Throwable t){
            Log.debug("[V2] Snapshot keepalive reflection skipped: @", t.toString());
        }
    }

    private static void handleClientEvents(byte[] payload){
        if(payload == null || payload.length == 0) return;
        try{
            V2EventBatcher.decodeAndDispatch(payload);
        }catch(Throwable t){
            Log.err("[V2] Error decoding V2 event batch", t);
        }
    }

    static int parseVersion(String payload){
        int idx = payload.indexOf("ver=");
        if(idx >= 0){
            return readDigits(payload, idx + 4);
        }
        idx = payload.indexOf("\"ver\"");
        if(idx >= 0){
            int colon = payload.indexOf(':', idx + 5);
            if(colon >= 0) return readDigits(payload, colon + 1);
        }
        return 0;
    }

    private static int readDigits(String s, int start){
        int i = start;
        while(i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '"')) i++;
        int val = 0;
        boolean any = false;
        while(i < s.length()){
            char c = s.charAt(i);
            if(c >= '0' && c <= '9'){
                val = val * 10 + (c - '0');
                any = true;
                i++;
            }else{
                break;
            }
        }
        return any ? val : 0;
    }
}
