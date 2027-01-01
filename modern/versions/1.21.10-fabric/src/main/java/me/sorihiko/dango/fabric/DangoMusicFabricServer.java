package me.sorihiko.dango.fabric;

import net.fabricmc.api.ModInitializer;

/**
 * Fabric 通用（主）入口：只注册「一起听歌」的服务端通道。
 * 专用服和集成服都会加载这里；客户端界面 / 渲染 / 按键全在 {@link DangoMusicFabric}，这里绝不碰客户端类。
 */
public class DangoMusicFabricServer implements ModInitializer {
    @Override
    public void onInitialize() {
        PartyNetwork.registerServer();
    }
}
