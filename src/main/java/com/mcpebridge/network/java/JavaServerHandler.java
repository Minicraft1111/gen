package com.mcpebridge.network.java;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mcpebridge.config.ProxyConfig;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.network.raknet.RakNetClient;
import com.mcpebridge.network.raknet.RakNetServerPinger;
import com.mcpebridge.protocol.java.JavaPacketIds;
import com.mcpebridge.protocol.pe.PeProtocolVersion;
import com.mcpebridge.registry.BlockPaletteTranslator;
import com.mcpebridge.session.BridgeSession;
import com.mcpebridge.skin.SkinService;
import com.mcpebridge.translator.PacketBridge;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.util.concurrent.ScheduledFuture;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Handles Java Edition 1.8.8 client lifecycle:
 * HANDSHAKE -> STATUS (Ping/MOTD) or LOGIN -> RakNet Connect (0.14.x–0.15.10) -> PLAY.
 */
public final class JavaServerHandler extends SimpleChannelInboundHandler<ByteBuf> {

    private static final Logger LOG = LoggerFactory.getLogger(JavaServerHandler.class);

    private enum ProtocolState {
        HANDSHAKE,
        STATUS,
        LOGIN,
        PLAY
    }

    private final ProxyConfig config;
    private final EventLoopGroup workerGroup;
    private final ExecutorService computeExecutor;
    private final BlockPaletteTranslator blockTranslator;
    private final RecipeRegistry recipeRegistry;

    private ProtocolState state = ProtocolState.HANDSHAKE;
    private BridgeSession session;
    private ScheduledFuture<?> keepAliveTask;

    public JavaServerHandler(
            ProxyConfig config,
            EventLoopGroup workerGroup,
            ExecutorService computeExecutor,
            BlockPaletteTranslator blockTranslator,
            RecipeRegistry recipeRegistry
    ) {
        this.config = config;
        this.workerGroup = workerGroup;
        this.computeExecutor = computeExecutor;
        this.blockTranslator = blockTranslator;
        this.recipeRegistry = recipeRegistry;
    }

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, ByteBuf msg) {
        if (!msg.isReadable()) {
            return;
        }
        switch (state) {
            case HANDSHAKE -> handleHandshake(ctx, msg);
            case STATUS -> handleStatus(ctx, msg);
            case LOGIN -> handleLogin(ctx, msg);
            case PLAY -> {
                if (session != null) {
                    PacketBridge.handleJavaPlayPacket(session, msg);
                }
            }
        }
    }

    private void handleHandshake(ChannelHandlerContext ctx, ByteBuf in) {
        int packetId = JavaVarIntCodec.readVarInt(in);
        if (packetId != 0x00) {
            ctx.close();
            return;
        }
        int protocolVersion = JavaVarIntCodec.readVarInt(in);
        JavaVarIntCodec.readString(in, 255);
        in.readUnsignedShort();
        int nextState = JavaVarIntCodec.readVarInt(in);

        if (nextState == 1) {
            state = ProtocolState.STATUS;
        } else if (nextState == 2) {
            if (protocolVersion != JavaPacketIds.PROTOCOL_VERSION) {
                sendLoginDisconnect(ctx, "Please connect with Minecraft Java Edition 1.8.8 (Protocol 47).");
                return;
            }
            state = ProtocolState.LOGIN;
        } else {
            ctx.close();
        }
    }

    private void handleStatus(ChannelHandlerContext ctx, ByteBuf in) {
        int packetId = JavaVarIntCodec.readVarInt(in);
        if (packetId == 0x00) {
            RakNetServerPinger.queryAsync(
                    workerGroup,
                    config.targetHost(),
                    config.targetPort(),
                    config.motd(),
                    config.maxPlayers()
            ).whenComplete((status, err) -> {
                if (!ctx.channel().isActive()) {
                    return;
                }
                RakNetServerPinger.ServerStatus effective = (status != null)
                        ? status
                        : new RakNetServerPinger.ServerStatus(config.motd(), 0, config.maxPlayers(), System.currentTimeMillis());
                ctx.executor().execute(() -> {
                    if (!ctx.channel().isActive()) {
                        return;
                    }
                    JsonObject root = new JsonObject();
                    JsonObject version = new JsonObject();
                    version.addProperty("name", "1.8.8");
                    version.addProperty("protocol", JavaPacketIds.PROTOCOL_VERSION);
                    root.add("version", version);

                    JsonObject players = new JsonObject();
                    players.addProperty("max", effective.maxPlayers());
                    players.addProperty("online", effective.onlinePlayers());
                    players.add("sample", new JsonArray());
                    root.add("players", players);

                    JsonObject desc = new JsonObject();
                    desc.addProperty("text", effective.motd());
                    root.add("description", desc);

                    ByteBuf out = ctx.alloc().buffer(128);
                    JavaVarIntCodec.writeVarInt(out, 0x00);
                    JavaVarIntCodec.writeString(out, root.toString());
                    ctx.writeAndFlush(out);
                });
            });
        } else if (packetId == 0x01) {
            long payload = in.readLong();
            ByteBuf pong = ctx.alloc().buffer(10);
            JavaVarIntCodec.writeVarInt(pong, 0x01);
            pong.writeLong(payload);
            ctx.writeAndFlush(pong);
            ctx.close();
        }
    }

    private void handleLogin(ChannelHandlerContext ctx, ByteBuf in) {
        int packetId = JavaVarIntCodec.readVarInt(in);
        if (packetId != JavaPacketIds.LOGIN_SB_START) {
            ctx.close();
            return;
        }

        String username = JavaVarIntCodec.readString(in, 16);
        String safeUsername = username.length() > 16 ? username.substring(0, 16) : username;
        UUID uuid = UUID.nameUUIDFromBytes(("OfflinePlayer:" + safeUsername).getBytes(StandardCharsets.UTF_8));

        this.session = new BridgeSession(ctx.channel(), config, computeExecutor, blockTranslator, recipeRegistry);
        this.session.username = safeUsername;
        this.session.uuid = uuid;

        if (config.compressionThreshold() >= 0) {
            ByteBuf setComp = ctx.alloc().buffer(6);
            JavaVarIntCodec.writeVarInt(setComp, JavaPacketIds.LOGIN_CB_SET_COMPRESSION);
            JavaVarIntCodec.writeVarInt(setComp, config.compressionThreshold());
            ctx.writeAndFlush(setComp);

            JavaCompressionCodec codec = ctx.pipeline().get(JavaCompressionCodec.class);
            if (codec != null) {
                codec.setThreshold(config.compressionThreshold());
            }
        }

        ByteBuf success = ctx.alloc().buffer(64);
        JavaVarIntCodec.writeVarInt(success, JavaPacketIds.LOGIN_CB_SUCCESS);
        JavaVarIntCodec.writeString(success, uuid.toString());
        JavaVarIntCodec.writeString(success, safeUsername);
        ctx.writeAndFlush(success);

        state = ProtocolState.PLAY;
        startKeepAliveLoop(ctx);
        connectUpstreamRakNet(ctx);
    }

    private void connectUpstreamRakNet(ChannelHandlerContext ctx) {
        InetSocketAddress target = new InetSocketAddress(config.targetHost(), config.targetPort());
        RakNetClient rakNet = new RakNetClient(
                workerGroup,
                computeExecutor,
                target,
                session.peVersion,
                session.autoNegotiateVersion,
                peBuf -> {
                    peBuf.retain();
                    ctx.executor().execute(() -> {
                        try {
                            PacketBridge.handlePePacket(session, peBuf);
                        } finally {
                            peBuf.release();
                        }
                    });
                },
                reason -> ctx.executor().execute(() -> {
                    if (session.autoNegotiateVersion && !session.spawned && !session.fallbackAttempted
                            && session.peVersion == PeProtocolVersion.MCPE_0_15) {
                        session.fallbackAttempted = true;
                        session.peVersion = PeProtocolVersion.MCPE_0_14;
                        LOG.info("Auto-falling back {} from MCPE 0.15.10 (p84) to 0.14.x (p70)", session.username);
                        connectUpstreamRakNet(ctx);
                        return;
                    }
                    LOG.info("Session {} closed: {}", session.username, reason);
                    if (ctx.channel().isActive()) {
                        ctx.close();
                    }
                }),
                detectedVersion -> {
                    session.peVersion = detectedVersion;
                    LOG.info("Detected MCPE backend framing for {}: {}", session.username, detectedVersion.displayName());
                }
        );
        session.rakNetClient = rakNet;
        CompletableFuture<SkinService.SkinProfile> rawSkinLookup = SkinService
                .resolveAsync(session.username, computeExecutor);
        CompletableFuture<SkinService.SkinProfile> skinFuture = rawSkinLookup
                .completeOnTimeout(SkinService.offlineFallback(session.username), 2400, TimeUnit.MILLISECONDS);

        rakNet.connect(config.connectTimeoutMs())
                .thenCombine(skinFuture, (ok, skin) -> skin)
                .whenComplete((skin, err) -> {
                    if (err != null) {
                        LOG.warn("Failed to connect RakNet backend for {}: {}", session.username, err.getMessage());
                        ctx.executor().execute(() -> ctx.close());
                        return;
                    }
                    session.applySkinProfile(skin);
                    ByteBuf loginPkt = PacketBridge.encodePeLoginPacket(ctx.alloc(), session);
                    rakNet.sendGamePacket(loginPkt, true);

                    if (!skin.hasMojangTextures()) {
                        rawSkinLookup.thenAccept(lateSkin -> {
                            if (lateSkin != null && lateSkin.hasMojangTextures() && ctx.channel().isActive()) {
                                ctx.executor().execute(() -> {
                                    session.applySkinProfile(lateSkin);
                                    if (session.spawned) {
                                        PacketBridge.refreshSelfTabSkin(session);
                                    }
                                });
                            }
                        });
                    }
                });
    }

    private void startKeepAliveLoop(ChannelHandlerContext ctx) {
        keepAliveTask = ctx.executor().scheduleAtFixedRate(() -> {
            if (ctx.channel().isActive() && state == ProtocolState.PLAY) {
                ByteBuf ka = ctx.alloc().buffer(6);
                JavaVarIntCodec.writeVarInt(ka, JavaPacketIds.PLAY_CB_KEEP_ALIVE);
                JavaVarIntCodec.writeVarInt(ka, (int) (System.currentTimeMillis() & 0x7FFFFFFF));
                ctx.writeAndFlush(ka);
            }
        }, 10, 10, TimeUnit.SECONDS);
    }

    private static void sendLoginDisconnect(ChannelHandlerContext ctx, String reason) {
        JsonObject json = new JsonObject();
        json.addProperty("text", reason);
        ByteBuf buf = ctx.alloc().buffer(64);
        JavaVarIntCodec.writeVarInt(buf, JavaPacketIds.LOGIN_CB_DISCONNECT);
        JavaVarIntCodec.writeString(buf, json.toString());
        ctx.writeAndFlush(buf).addListener(f -> ctx.close());
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        if (keepAliveTask != null) {
            keepAliveTask.cancel(false);
        }
        if (session != null) {
            session.cancelPendingEat();
            session.cancelPendingPosLook();
            if (session.rakNetClient != null) {
                session.rakNetClient.close("Java client disconnected");
            }
        }
        super.channelInactive(ctx);
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        LOG.warn("Java channel error: {}", cause.getMessage());
        ctx.close();
    }
}
