package mindustryX.features.net.v2;

import arc.Core;
import arc.Events;
import arc.util.Log;
import mindustry.Vars;
import mindustry.game.EventType;
import mindustry.mod.Mod;

/**
 * Standalone hidden client Mod entry point for MDTX Narrowband (MDTX 带宽优化).
 * Registers V2 client binary/text packet handlers without touching vanilla packet IDs,
 * allowing seamless connection to both V2-enabled optimized servers and vanilla v160.8 servers.
 */
public class V2ClientMod extends Mod{
    private boolean hooksRegistered = false;

    @Override
    public void init(){
        registerHooks();

        Events.on(EventType.ClientLoadEvent.class, e -> registerHooks());

        // Trigger V2 handshake when connecting to a multiplayer server (idempotent if NetClient hook also triggers it).
        Events.on(EventType.WorldLoadEvent.class, e -> {
            if(Vars.net != null && Vars.net.client()){
                Core.app.post(() -> {
                    if(Vars.net != null && Vars.net.client() && !V2Protocol.isClientV2Active()){
                        V2Protocol.sendHelloFromClient();
                    }
                });
            }
        });

        // Reset client dead-reckoning & active state cleanly upon disconnect or map reset.
        Events.on(EventType.ResetEvent.class, e -> V2Protocol.onClientReset());
    }

    private void registerHooks(){
        if(Vars.netClient != null){
            V2Protocol.initClient(Vars.netClient);
            if(!hooksRegistered){
                hooksRegistered = true;
                Log.info("[V2] MDTX Narrowband client mod initialized (ver=@).", V2Protocol.PROTOCOL_VERSION);
            }
        }
    }
}
