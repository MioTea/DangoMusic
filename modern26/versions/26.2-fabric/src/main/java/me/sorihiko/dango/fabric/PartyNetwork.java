package me.sorihiko.dango.fabric;

import me.sorihiko.dango.party.PartyNet;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;

/**
 * 一起听歌经当前服务器同步的网络包（专用服、局域网 / 内网穿透联机均可）。
 * 只负责把一段段文字收发出去，拆包、拼包和房间数据都在 {@link PartyNet}。
 * 通道是可选的：没装这个 mod 的玩家照样能进服务器，只是不会走这条路。
 *
 * 服务端部分只依赖服务端 / 公共类；客户端部分单独放在 {@link PartyClientNetwork}，
 * 专用服不会加载任何客户端类。
 */
final class PartyNetwork {
    private PartyNetwork() {}

    /** 一个包：一段文字 */
    record Frame(String data) implements CustomPacketPayload {
        static final Type<Frame> TYPE = new Type<>(Identifier.fromNamespaceAndPath("dangomusic", "party"));
        static final StreamCodec<RegistryFriendlyByteBuf, Frame> CODEC = StreamCodec.of(
            (buf, frame) -> buf.writeUtf(frame.data(), 32767), buf -> new Frame(buf.readUtf(32767)));

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /** 当前服务器（专用服 / 集成服），由服务端生命周期事件维护 */
    private static volatile MinecraftServer currentServer;

    /** 服务端和客户端两半各自安装，合成一个转发器，先后顺序不影响 */
    private static volatile PartyNet.Link serverLink;
    private static volatile PartyNet.Link clientLink;
    private static final PartyNet.Link LINK = new PartyNet.Link() {
        @Override
        public boolean toServer(String frame) {
            PartyNet.Link link = clientLink;
            return link != null && link.toServer(frame);
        }

        @Override
        public void toPlayer(UUID player, String frame) {
            PartyNet.Link link = serverLink;
            if (link != null) link.toPlayer(player, frame);
        }
    };

    private static boolean payloadsRegistered;

    /** 主入口和客户端入口都会调，保证只向注册表登记一次 */
    static synchronized void ensurePayloadsRegistered() {
        if (payloadsRegistered) return;
        payloadsRegistered = true;
        PayloadTypeRegistry.serverboundPlay().register(Frame.TYPE, Frame.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(Frame.TYPE, Frame.CODEC);
    }

    /** 只注册一次：同一个通道注册两次，新版本的加载器会直接让游戏启动失败 */
    private static boolean serverRegistered;

    /** 专用服和集成服都走 main 入口，这里只注册服务端的一半 */
    static synchronized void registerServer() {
        if (serverRegistered) return;
        serverRegistered = true;
        ensurePayloadsRegistered();
        ServerPlayNetworking.registerGlobalReceiver(Frame.TYPE, (frame, context) ->
            PartyNet.serverReceived(context.player().getUUID(), frame.data()));
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> PartyNet.playerLeft(handler.getPlayer().getUUID()));
        ServerLifecycleEvents.SERVER_STARTING.register(server -> currentServer = server);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            if (currentServer == server) currentServer = null;
        });
        ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
            if (currentServer == server) currentServer = null;
            PartyNet.serverStopped();
        });
        serverLink = new PartyNet.Link() {
            @Override
            public boolean toServer(String frame) {
                return false;
            }

            @Override
            public void toPlayer(UUID player, String frame) {
                MinecraftServer server = currentServer;
                ServerPlayer p = server == null ? null : server.getPlayerList().getPlayer(player);
                if (p != null && ServerPlayNetworking.canSend(p, Frame.TYPE)) {
                    ServerPlayNetworking.send(p, new Frame(frame));
                }
            }
        };
        PartyNet.INSTANCE.setLink(LINK);
    }

    /** 只在客户端入口调用；真正的客户端实现在 {@link PartyClientNetwork} */
    static void registerClient() {
        PartyClientNetwork.register();
    }

    static synchronized void setClientLink(PartyNet.Link link) {
        clientLink = link;
        PartyNet.INSTANCE.setLink(LINK);
    }
}
