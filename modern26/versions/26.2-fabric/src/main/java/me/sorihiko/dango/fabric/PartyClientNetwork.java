package me.sorihiko.dango.fabric;

import me.sorihiko.dango.party.PartyNet;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;

import java.util.UUID;

/**
 * 一起听歌的客户端半边：只在物理客户端加载，专用服不会碰到这里。
 */
final class PartyClientNetwork {
    private PartyClientNetwork() {}

    /** 只注册一次：同一个通道注册两次，新版本的加载器会直接让游戏启动失败 */
    private static boolean registered;

    static synchronized void register() {
        if (registered) return;
        registered = true;
        PartyNetwork.ensurePayloadsRegistered();
        ClientPlayNetworking.registerGlobalReceiver(PartyNetwork.Frame.TYPE, (frame, context) ->
            PartyNet.clientReceived(frame.data()));
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> PartyNet.clientDisconnected());
        PartyNetwork.setClientLink(new PartyNet.Link() {
            @Override
            public boolean toServer(String frame) {
                if (!ClientPlayNetworking.canSend(PartyNetwork.Frame.TYPE)) return false;
                ClientPlayNetworking.send(new PartyNetwork.Frame(frame));
                return true;
            }

            @Override
            public void toPlayer(UUID player, String frame) {
                // 服务端半边由 PartyNetwork 处理
            }
        });
    }
}
