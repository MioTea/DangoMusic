package me.sorihiko.dango.neoforge;

import me.sorihiko.dango.modern.McCompat;
import me.sorihiko.dango.modern.ModernDango;
import me.sorihiko.dango.modern.ModernKeyBindings;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import net.neoforged.neoforge.client.event.lifecycle.ClientStoppingEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * NeoForge 入口：启动 mod，把 NeoForge 的事件转成 mod 自己的事件。
 * 服务端也会构造这个类（用于「一起听歌」的服务器同步通道）；
 * 客户端专属的按键、渲染、声音和生命周期监听只在客户端注册，其它代码和 Fabric 版共用。
 */
@Mod("dangomusic")
public class DangoMusicNeoForge {

    public DangoMusicNeoForge(IEventBus modBus) {
        PartyNetwork.register(modBus);
        if (FMLEnvironment.getDist().isClient()) {
            Client.register(modBus);
        }
    }

    /** 仅客户端使用的监听，单独隔离以免专用服加载客户端类 */
    private static final class Client {
        static void register(IEventBus modBus) {
            modBus.addListener((RegisterKeyMappingsEvent event) -> ModernKeyBindings.register(event::register));
            // 这个版本的 NeoForge 加载 mod 时游戏本体（Minecraft）还没创建，
            // 读配置文件夹等都要用到它，所以等第一个游戏 tick 再启动
            NeoForge.EVENT_BUS.addListener(Client::onClientTick);
            NeoForge.EVENT_BUS.addListener(Client::onPlaySound);
            NeoForge.EVENT_BUS.addListener(Client::onRenderLevel);
            NeoForge.EVENT_BUS.addListener((ClientStoppingEvent event) -> McCompat.releaseLayers());
        }

        /** 原版音乐让路：放歌时拦掉原版要开始放的背景音乐（音乐盒是 RECORDS，不受影响） */
        private static void onPlaySound(net.neoforged.neoforge.client.event.sound.PlaySoundEvent event) {
            if (me.sorihiko.dango.platform.VanillaMusicHold.active && event.getSound() != null
                    && event.getSound().getSource() == net.minecraft.sounds.SoundSource.MUSIC) event.setSound(null);
        }

        /** 每个游戏 tick 开头 */
        private static void onClientTick(ClientTickEvent.Pre event) {
            ModernDango.start();   // 只有第一次会真正启动
            ModernDango.tick();
        }

        /** 整个世界画完（含天气、云），画手和 HUD 之前 */
        private static void onRenderLevel(RenderLevelStageEvent.AfterLevel event) {
            ModernDango.worldRenderEnd();
        }
    }
}
