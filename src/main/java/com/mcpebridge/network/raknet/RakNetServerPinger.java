package com.mcpebridge.network.raknet;

import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Queries downstream MCPE servers using RakNet Unconnected Ping (0x01 -> 0x1C)
 * to proxy live server name (MOTD), online player count, and max player capacity.
 */
public final class RakNetServerPinger {

    public record ServerStatus(String motd, int onlinePlayers, int maxPlayers, long fetchedAtMs) {
    }

    private static final long CACHE_TTL_MS = 2500L;
    private static final int PING_TIMEOUT_MS = 600;
    private static final ConcurrentMap<String, ServerStatus> CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentMap<String, CompletableFuture<ServerStatus>> IN_FLIGHT = new ConcurrentHashMap<>();

    private RakNetServerPinger() {
    }

    public static CompletableFuture<ServerStatus> queryAsync(
            EventLoopGroup group,
            String host,
            int port,
            String fallbackMotd,
            int fallbackMaxPlayers
    ) {
        String key = host + ":" + port;
        long now = System.currentTimeMillis();
        ServerStatus cached = CACHE.get(key);
        if (cached != null && (now - cached.fetchedAtMs()) < CACHE_TTL_MS) {
            return CompletableFuture.completedFuture(cached);
        }

        CompletableFuture<ServerStatus> fallback = CompletableFuture.completedFuture(
                cached != null ? cached : new ServerStatus(fallbackMotd, 0, fallbackMaxPlayers, now)
        );
        if (group == null || group.isShuttingDown()) {
            return fallback;
        }

        CompletableFuture<ServerStatus> existing = IN_FLIGHT.get(key);
        if (existing != null) {
            return existing;
        }

        CompletableFuture<ServerStatus> promise = new CompletableFuture<>();
        CompletableFuture<ServerStatus> prev = IN_FLIGHT.putIfAbsent(key, promise);
        if (prev != null) {
            return prev;
        }

        InetSocketAddress target = new InetSocketAddress(host, port);
        long pingId = ThreadLocalRandom.current().nextLong();
        Bootstrap bootstrap = new Bootstrap()
                .group(group)
                .channel(NioDatagramChannel.class)
                .handler(new SimpleChannelInboundHandler<DatagramPacket>() {
                    @Override
                    protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket msg) {
                        ByteBuf content = msg.content();
                        if (content.readableBytes() < 35) {
                            return;
                        }
                        int pid = content.readUnsignedByte();
                        if (pid != RakNetConstants.ID_UNCONNECTED_PONG) {
                            return;
                        }
                        content.readLong(); // ping time
                        content.readLong(); // server GUID
                        content.skipBytes(16); // offline magic
                        int len = content.readUnsignedShort();
                        if (len <= 0 || content.readableBytes() < len) {
                            return;
                        }
                        byte[] bytes = new byte[len];
                        content.readBytes(bytes);
                        String raw = new String(bytes, StandardCharsets.UTF_8);
                        ServerStatus parsed = parseUnconnectedPongPayload(raw, fallbackMotd, fallbackMaxPlayers);
                        CACHE.put(key, parsed);
                        promise.complete(parsed);
                        ctx.close();
                    }

                    @Override
                    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                        ctx.close();
                    }
                });

        bootstrap.bind(0).addListener(bindFuture -> {
            if (!bindFuture.isSuccess()) {
                IN_FLIGHT.remove(key, promise);
                promise.complete(cached != null ? cached : new ServerStatus(fallbackMotd, 0, fallbackMaxPlayers, System.currentTimeMillis()));
                return;
            }
            Channel ch = ((io.netty.channel.ChannelFuture) bindFuture).channel();
            ByteBuf ping = ch.alloc().buffer(33);
            ping.writeByte(RakNetConstants.ID_UNCONNECTED_PING);
            ping.writeLong(System.currentTimeMillis());
            ping.writeBytes(RakNetConstants.OFFLINE_MESSAGE_MAGIC);
            ping.writeLong(pingId);
            ch.writeAndFlush(new DatagramPacket(ping, target));

            ch.eventLoop().schedule(() -> {
                if (!promise.isDone()) {
                    promise.complete(cached != null ? cached : new ServerStatus(fallbackMotd, 0, fallbackMaxPlayers, System.currentTimeMillis()));
                }
                ch.close();
            }, PING_TIMEOUT_MS, TimeUnit.MILLISECONDS);

            promise.whenComplete((res, err) -> {
                IN_FLIGHT.remove(key, promise);
                if (ch.isActive()) {
                    ch.close();
                }
            });
        });

        return promise;
    }

    public static ServerStatus parseUnconnectedPongPayload(String raw, String fallbackMotd, int fallbackMaxPlayers) {
        long now = System.currentTimeMillis();
        if (raw == null || raw.isEmpty()) {
            return new ServerStatus(fallbackMotd, 0, fallbackMaxPlayers, now);
        }
        // Unescape PocketMine escaped semicolons before splitting
        String sentinel = "\u0000";
        String normalized = raw.replace("\\;", sentinel);
        String[] parts = normalized.split(";", -1);
        if (parts.length < 2 || !"MCPE".equalsIgnoreCase(parts[0])) {
            return new ServerStatus(fallbackMotd, 0, fallbackMaxPlayers, now);
        }
        String motd = parts[1].replace(sentinel, ";");
        if (motd.isEmpty()) {
            motd = fallbackMotd;
        }
        int online = 0;
        int max = fallbackMaxPlayers;
        if (parts.length >= 5) {
            try {
                online = Math.max(0, Integer.parseInt(parts[4].trim()));
            } catch (NumberFormatException ignored) {
                online = 0;
            }
        }
        if (parts.length >= 6) {
            try {
                int parsedMax = Integer.parseInt(parts[5].trim());
                if (parsedMax > 0) {
                    max = parsedMax;
                }
            } catch (NumberFormatException ignored) {
                max = fallbackMaxPlayers;
            }
        }
        return new ServerStatus(motd, online, max, now);
    }
}
