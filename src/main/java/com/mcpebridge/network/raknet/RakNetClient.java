package com.mcpebridge.network.raknet;

import com.mcpebridge.protocol.pe.PePacketIds;
import com.mcpebridge.protocol.pe.PeProtocolVersion;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.channel.socket.DatagramPacket;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/**
 * Asynchronous multi-core Netty UDP RakNet client supporting MCPE 0.14.x–0.15.10.
 * Manages RakNet 6/7/8 protocol fallback, MTU fragmentation/reassembly, ACK/NACK reliability,
 * 0x8E (p70) and 0xFE (p84) framing, and ordered off-loaded parallel BatchPacket zlib compression/decompression.
 */
public final class RakNetClient {

    private static final Logger LOG = LoggerFactory.getLogger(RakNetClient.class);

    private static final ThreadLocal<Deflater> THREAD_DEFLATER = ThreadLocal.withInitial(() -> new Deflater(7));
    private static final ThreadLocal<Inflater> THREAD_INFLATER = ThreadLocal.withInitial(Inflater::new);

    public enum State {
        DISCONNECTED,
        HANDSHAKING_1,
        HANDSHAKING_2,
        CONNECTING,
        CONNECTED
    }

    private record RecoveryEntry(byte[] datagram, long sentAtMs) {
    }

    private record OrderedPendingFrame(int orderIndex, byte[] payload, long arrivedAtMs) {
    }

    private static final class OrderedChannelState {
        int expectedOrderIndex = 0;
        final Map<Integer, OrderedPendingFrame> pending = new HashMap<>();
    }

    private final EventLoopGroup eventLoopGroup;
    private final ExecutorService computeExecutor;
    private final InetSocketAddress remoteAddress;
    private final long clientGuid = ThreadLocalRandom.current().nextLong();
    private final Consumer<ByteBuf> gamePacketConsumer;
    private final Consumer<String> disconnectConsumer;
    private final Consumer<PeProtocolVersion> versionDetectedConsumer;
    private final boolean autoDetectWrapper;

    private volatile PeProtocolVersion activeVersion;
    private volatile int rakNetProtocolVersion;
    private volatile State state = State.DISCONNECTED;
    private volatile int mtuSize = RakNetConstants.DEFAULT_MTU_SIZE;
    private volatile Channel channel;
    private ScheduledFuture<?> tickTask;

    private final AtomicInteger sendSequence = new AtomicInteger(0);
    private final AtomicInteger messageIndex = new AtomicInteger(0);
    private final AtomicInteger orderIndex = new AtomicInteger(0);
    private final AtomicInteger splitIdCounter = new AtomicInteger(0);
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private final Map<Integer, RecoveryEntry> recoveryQueue = new ConcurrentHashMap<>();
    private final List<Integer> pendingAcks = new ArrayList<>();
    private final List<Integer> pendingNacks = new ArrayList<>();
    private int highestReceivedSeq = -1;
    private long lastPingSentMs = 0L;

    private final Set<Integer> seenMessageIndices = new HashSet<>();
    private final Deque<Integer> seenMessageOrder = new ArrayDeque<>();
    private final Map<Integer, OrderedChannelState> orderedChannels = new HashMap<>();

    private final AtomicLong nextBatchTicket = new AtomicLong(0L);
    private long nextDeliverTicket = 0L;
    private final Object deliveryLock = new Object();
    private final Map<Long, List<byte[]>> completedOrderedPayloads = new ConcurrentHashMap<>();

    private final Map<Integer, SplitBuffer> splitAssemblies = new ConcurrentHashMap<>();
    private final CompletableFuture<Void> connectedFuture = new CompletableFuture<>();
    private volatile long lastRecvMillis = System.currentTimeMillis();

    public RakNetClient(
            EventLoopGroup eventLoopGroup,
            ExecutorService computeExecutor,
            InetSocketAddress remoteAddress,
            PeProtocolVersion initialVersion,
            boolean autoDetectWrapper,
            Consumer<ByteBuf> gamePacketConsumer,
            Consumer<String> disconnectConsumer,
            Consumer<PeProtocolVersion> versionDetectedConsumer
    ) {
        this.eventLoopGroup = eventLoopGroup;
        this.computeExecutor = computeExecutor;
        this.remoteAddress = remoteAddress;
        this.activeVersion = initialVersion;
        this.rakNetProtocolVersion = initialVersion.defaultRakNetProtocol();
        this.autoDetectWrapper = autoDetectWrapper;
        this.gamePacketConsumer = gamePacketConsumer;
        this.disconnectConsumer = disconnectConsumer;
        this.versionDetectedConsumer = versionDetectedConsumer;
    }

    public CompletableFuture<Void> connect(int timeoutMs) {
        Bootstrap bootstrap = new Bootstrap();
        bootstrap.group(eventLoopGroup)
                .channel(NioDatagramChannel.class)
                .option(ChannelOption.SO_RCVBUF, 2 * 1024 * 1024)
                .option(ChannelOption.SO_SNDBUF, 2 * 1024 * 1024)
                .handler(new RakNetInboundHandler());

        ChannelFuture bindFuture = bootstrap.bind(0);
        bindFuture.addListener(f -> {
            if (!f.isSuccess()) {
                connectedFuture.completeExceptionally(f.cause());
                return;
            }
            this.channel = bindFuture.channel();
            this.state = State.HANDSHAKING_1;
            sendOpenConnectionRequest1(mtuSize);

            this.tickTask = channel.eventLoop().scheduleAtFixedRate(this::onTick, 50, 50, TimeUnit.MILLISECONDS);
            channel.eventLoop().schedule(() -> {
                if (!connectedFuture.isDone()) {
                    connectedFuture.completeExceptionally(new IllegalStateException("RakNet connection timed out"));
                    close("RakNet handshake timeout");
                }
            }, timeoutMs, TimeUnit.MILLISECONDS);
        });

        return connectedFuture;
    }

    public boolean isConnected() {
        return state == State.CONNECTED && !closed.get();
    }

    public PeProtocolVersion getActiveVersion() {
        return activeVersion;
    }

    public void setActiveVersion(PeProtocolVersion version) {
        this.activeVersion = version;
    }

    public void sendGamePacket(ByteBuf payload, boolean immediate) {
        if (!isConnected()) {
            ReferenceCountUtil.release(payload);
            return;
        }
        final byte[] raw;
        try {
            raw = new byte[payload.readableBytes() + 1];
            raw[0] = (byte) activeVersion.wrapperByte();
            payload.readBytes(raw, 1, raw.length - 1);
        } finally {
            ReferenceCountUtil.release(payload);
        }
        Channel ch = this.channel;
        if (ch == null || !ch.isActive()) {
            return;
        }
        if (ch.eventLoop().inEventLoop()) {
            sendEncapsulated(raw, RakNetConstants.RELIABILITY_RELIABLE_ORDERED, 0, immediate);
        } else {
            ch.eventLoop().execute(() -> {
                if (isConnected()) {
                    sendEncapsulated(raw, RakNetConstants.RELIABILITY_RELIABLE_ORDERED, 0, immediate);
                }
            });
        }
    }

    public void sendBatchedGamePacket(ByteBuf innerPacket) {
        if (!isConnected()) {
            ReferenceCountUtil.release(innerPacket);
            return;
        }
        final PeProtocolVersion ver = this.activeVersion;
        final byte[] framed;
        try {
            int len = innerPacket.readableBytes();
            framed = new byte[4 + len];
            framed[0] = (byte) ((len >>> 24) & 0xFF);
            framed[1] = (byte) ((len >>> 16) & 0xFF);
            framed[2] = (byte) ((len >>> 8) & 0xFF);
            framed[3] = (byte) (len & 0xFF);
            innerPacket.readBytes(framed, 4, len);
        } finally {
            ReferenceCountUtil.release(innerPacket);
        }

        computeExecutor.execute(() -> {
            if (!isConnected()) {
                return;
            }
            Deflater deflater = THREAD_DEFLATER.get();
            deflater.reset();
            deflater.setInput(framed);
            deflater.finish();
            byte[] tmp = new byte[framed.length + 128];
            int written = deflater.deflate(tmp);
            byte[] compressed = Arrays.copyOf(tmp, written);

            Channel ch = this.channel;
            if (ch == null || !ch.isActive()) {
                return;
            }
            ch.eventLoop().execute(() -> {
                if (!isConnected()) {
                    return;
                }
                ByteBuf batch = ch.alloc().buffer(1 + 4 + compressed.length);
                batch.writeByte(PePacketIds.wireId(ver, PePacketIds.LogicalPacket.BATCH));
                batch.writeInt(compressed.length);
                batch.writeBytes(compressed);
                sendGamePacket(batch, false);
            });
        });
    }

    public void close(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Channel ch = this.channel;
        State prevState = this.state;
        state = State.DISCONNECTED;
        if (tickTask != null) {
            tickTask.cancel(false);
        }
        Runnable teardown = () -> {
            if (prevState == State.CONNECTED && ch != null && ch.isActive()) {
                sendEncapsulated(new byte[]{(byte) RakNetConstants.ID_DISCONNECTION_NOTIFICATION},
                        RakNetConstants.RELIABILITY_RELIABLE, 0, true);
            }
            if (ch != null) {
                ch.close();
            }
            splitAssemblies.clear();
            recoveryQueue.clear();
            completedOrderedPayloads.clear();
            seenMessageIndices.clear();
            seenMessageOrder.clear();
            orderedChannels.clear();
            disconnectConsumer.accept(reason);
        };
        if (ch != null && !ch.eventLoop().inEventLoop()) {
            ch.eventLoop().execute(teardown);
        } else {
            teardown.run();
        }
    }

    private void onTick() {
        if (closed.get() || channel == null || !channel.isActive()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (state == State.HANDSHAKING_1) {
            sendOpenConnectionRequest1(Math.max(RakNetConstants.MIN_MTU_SIZE, mtuSize - 100));
        } else if (state == State.HANDSHAKING_2) {
            sendOpenConnectionRequest2();
        } else if (state == State.CONNECTED) {
            if (now - lastRecvMillis > 20_000L) {
                close("MCPE backend RakNet timeout");
                return;
            }
            if (now - lastPingSentMs >= 2000L) {
                lastPingSentMs = now;
                sendConnectedPing(now);
            }
        }

        flushAckQueue();
        evictStaleSplits(now);
        evictStaleRecovery(now);
        flushStalledOrderedChannels(now);
    }

    private void flushAckQueue() {
        synchronized (pendingAcks) {
            if (!pendingAcks.isEmpty()) {
                ByteBuf out = channel.alloc().buffer(64);
                AcknowledgePacket.encode(out, RakNetConstants.ID_ACK, pendingAcks);
                pendingAcks.clear();
                channel.writeAndFlush(new DatagramPacket(out, remoteAddress));
            }
        }
        synchronized (pendingNacks) {
            if (!pendingNacks.isEmpty()) {
                ByteBuf out = channel.alloc().buffer(64);
                AcknowledgePacket.encode(out, RakNetConstants.ID_NACK, pendingNacks);
                pendingNacks.clear();
                channel.writeAndFlush(new DatagramPacket(out, remoteAddress));
            }
        }
    }

    private void evictStaleSplits(long now) {
        Iterator<Map.Entry<Integer, SplitBuffer>> it = splitAssemblies.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().createdAt > 10_000L) {
                it.remove();
            }
        }
    }

    private void evictStaleRecovery(long now) {
        if (recoveryQueue.isEmpty()) {
            return;
        }
        Iterator<Map.Entry<Integer, RecoveryEntry>> it = recoveryQueue.entrySet().iterator();
        while (it.hasNext()) {
            if (now - it.next().getValue().sentAtMs() > 15_000L) {
                it.remove();
            }
        }
    }

    private void flushStalledOrderedChannels(long now) {
        for (OrderedChannelState ch : orderedChannels.values()) {
            if (ch.pending.isEmpty()) {
                continue;
            }
            OrderedPendingFrame oldest = null;
            for (OrderedPendingFrame f : ch.pending.values()) {
                if (oldest == null || seqDiff24(f.orderIndex(), oldest.orderIndex()) < 0) {
                    oldest = f;
                }
            }
            if (oldest != null && now - oldest.arrivedAtMs() > 2500L) {
                ch.expectedOrderIndex = oldest.orderIndex();
                drainOrderedChannel(ch);
            }
        }
    }

    private void sendOpenConnectionRequest1(int mtu) {
        this.mtuSize = mtu;
        int padding = Math.max(0, mtu - 18 - 28);
        ByteBuf buf = channel.alloc().buffer(18 + padding);
        buf.writeByte(RakNetConstants.ID_OPEN_CONNECTION_REQUEST_1);
        buf.writeBytes(RakNetConstants.OFFLINE_MESSAGE_MAGIC);
        buf.writeByte(rakNetProtocolVersion);
        buf.writeZero(padding);
        channel.writeAndFlush(new DatagramPacket(buf, remoteAddress));
    }

    private void sendOpenConnectionRequest2() {
        ByteBuf buf = channel.alloc().buffer(34);
        buf.writeByte(RakNetConstants.ID_OPEN_CONNECTION_REQUEST_2);
        buf.writeBytes(RakNetConstants.OFFLINE_MESSAGE_MAGIC);
        writeAddress(buf, remoteAddress);
        buf.writeShort(mtuSize);
        buf.writeLong(clientGuid);
        channel.writeAndFlush(new DatagramPacket(buf, remoteAddress));
    }

    private void sendClientConnect() {
        ByteBuf buf = Unpooled.buffer(18);
        try {
            buf.writeByte(RakNetConstants.ID_CONNECTION_REQUEST);
            buf.writeLong(clientGuid);
            buf.writeLong(System.currentTimeMillis());
            buf.writeByte(0);
            byte[] raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
            sendEncapsulated(raw, RakNetConstants.RELIABILITY_RELIABLE_ORDERED, 0, true);
        } finally {
            buf.release();
        }
    }

    private void sendClientHandshake(long serverPingTime) {
        ByteBuf buf = Unpooled.buffer(96);
        try {
            buf.writeByte(RakNetConstants.ID_NEW_INCOMING_CONNECTION);
            writeAddress(buf, remoteAddress);
            for (int i = 0; i < 10; i++) {
                writeAddress(buf, new InetSocketAddress("0.0.0.0", 0));
            }
            buf.writeLong(serverPingTime);
            buf.writeLong(System.currentTimeMillis());
            byte[] raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
            sendEncapsulated(raw, RakNetConstants.RELIABILITY_RELIABLE_ORDERED, 0, true);
        } finally {
            buf.release();
        }
    }

    private void sendConnectedPing(long time) {
        ByteBuf buf = Unpooled.buffer(9);
        try {
            buf.writeByte(RakNetConstants.ID_CONNECTED_PING);
            buf.writeLong(time);
            byte[] raw = new byte[buf.readableBytes()];
            buf.readBytes(raw);
            sendEncapsulated(raw, RakNetConstants.RELIABILITY_UNRELIABLE, 0, false);
        } finally {
            buf.release();
        }
    }

    private void sendEncapsulated(byte[] payload, int reliability, int orderChannel, boolean immediate) {
        if (channel == null || !channel.isActive()) {
            return;
        }
        int maxPayload = Math.max(256, mtuSize - 64);
        int orderIdx = (reliability <= 4 && reliability != 2) ? orderIndex.getAndIncrement() : -1;

        if (payload.length <= maxPayload) {
            EncapsulatedPacket frame = new EncapsulatedPacket();
            frame.reliability = reliability;
            frame.hasSplit = false;
            frame.messageIndex = (reliability >= 2) ? messageIndex.getAndIncrement() : -1;
            frame.orderIndex = orderIdx;
            frame.orderChannel = orderChannel;
            frame.payload = payload;
            sendDataFrame(frame);
        } else {
            int splitCount = (payload.length + maxPayload - 1) / maxPayload;
            int splitId = splitIdCounter.getAndIncrement() & 0xFFFF;
            for (int i = 0; i < splitCount; i++) {
                int start = i * maxPayload;
                int len = Math.min(maxPayload, payload.length - start);
                EncapsulatedPacket chunk = new EncapsulatedPacket();
                chunk.reliability = reliability;
                chunk.hasSplit = true;
                chunk.messageIndex = messageIndex.getAndIncrement();
                chunk.orderIndex = orderIdx;
                chunk.orderChannel = orderChannel;
                chunk.splitCount = splitCount;
                chunk.splitId = splitId;
                chunk.splitIndex = i;
                chunk.payload = Arrays.copyOfRange(payload, start, start + len);
                sendDataFrame(chunk);
            }
        }
        if (immediate) {
            channel.flush();
        }
    }

    private void sendDataFrame(EncapsulatedPacket frame) {
        int seq = sendSequence.getAndIncrement() & 0xFFFFFF;
        ByteBuf buf = channel.alloc().buffer(4 + frame.encodedSize());
        buf.writeByte(RakNetConstants.DATA_PACKET_4);
        buf.writeMediumLE(seq);
        frame.encode(buf);

        if (frame.reliability >= RakNetConstants.RELIABILITY_RELIABLE) {
            byte[] copy = new byte[buf.readableBytes()];
            buf.getBytes(buf.readerIndex(), copy);
            recoveryQueue.put(seq, new RecoveryEntry(copy, System.currentTimeMillis()));
        }

        channel.writeAndFlush(new DatagramPacket(buf, remoteAddress));
    }

    private static void writeAddress(ByteBuf out, InetSocketAddress addr) {
        byte[] ip = addr.getAddress().getAddress();
        if (ip.length == 4) {
            out.writeByte(4);
            for (byte b : ip) {
                out.writeByte((~b) & 0xFF);
            }
            out.writeShort(addr.getPort());
        } else {
            out.writeByte(4);
            out.writeInt(~0x7F000001);
            out.writeShort(addr.getPort());
        }
    }

    private static void skipAddress(ByteBuf in) {
        int version = in.readUnsignedByte();
        if (version == 4) {
            in.skipBytes(6);
        } else {
            in.skipBytes(26);
        }
    }

    private final class RakNetInboundHandler extends SimpleChannelInboundHandler<DatagramPacket> {

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, DatagramPacket datagram) {
            lastRecvMillis = System.currentTimeMillis();
            ByteBuf buf = datagram.content();
            if (!buf.isReadable()) {
                return;
            }
            int packetId = buf.readUnsignedByte();

            if (packetId == RakNetConstants.ID_INCOMPATIBLE_PROTOCOL_VERSION && state == State.HANDSHAKING_1) {
                if (buf.readableBytes() >= 1) {
                    int serverProto = buf.readUnsignedByte();
                    if (serverProto != rakNetProtocolVersion && serverProto >= 5 && serverProto <= 9) {
                        LOG.info("Switching RakNet protocol {} -> {} per server response", rakNetProtocolVersion, serverProto);
                        rakNetProtocolVersion = serverProto;
                        sendOpenConnectionRequest1(mtuSize);
                        return;
                    }
                }
                close("Incompatible RakNet protocol version");
                return;
            }

            if (packetId == RakNetConstants.ID_OPEN_CONNECTION_REPLY_1 && state == State.HANDSHAKING_1) {
                buf.skipBytes(16);
                buf.readLong();
                buf.readBoolean();
                mtuSize = Math.min(mtuSize, buf.readUnsignedShort());
                state = State.HANDSHAKING_2;
                sendOpenConnectionRequest2();
                return;
            }

            if (packetId == RakNetConstants.ID_OPEN_CONNECTION_REPLY_2 && state == State.HANDSHAKING_2) {
                buf.skipBytes(16);
                buf.readLong();
                skipAddress(buf);
                mtuSize = Math.min(mtuSize, buf.readUnsignedShort());
                state = State.CONNECTING;
                sendClientConnect();
                return;
            }

            if (packetId == RakNetConstants.ID_ACK) {
                for (int seq : AcknowledgePacket.decode(buf)) {
                    recoveryQueue.remove(seq);
                }
                return;
            }

            if (packetId == RakNetConstants.ID_NACK) {
                for (int seq : AcknowledgePacket.decode(buf)) {
                    RecoveryEntry entry = recoveryQueue.get(seq);
                    if (entry != null) {
                        byte[] raw = entry.datagram();
                        ByteBuf resend = ctx.alloc().buffer(raw.length);
                        resend.writeBytes(raw);
                        ctx.writeAndFlush(new DatagramPacket(resend, remoteAddress));
                    }
                }
                return;
            }

            if (packetId >= RakNetConstants.DATA_PACKET_MIN && packetId <= RakNetConstants.DATA_PACKET_MAX) {
                int seq = buf.readUnsignedMediumLE();
                synchronized (pendingAcks) {
                    pendingAcks.add(seq);
                }
                if (highestReceivedSeq >= 0) {
                    int diff = seqDiff24(seq, highestReceivedSeq);
                    if (diff > 1 && diff < 1024) {
                        synchronized (pendingNacks) {
                            for (int step = 1; step < diff; step++) {
                                pendingNacks.add((highestReceivedSeq + step) & 0xFFFFFF);
                            }
                        }
                    }
                    if (diff > 0) {
                        highestReceivedSeq = seq;
                    }
                } else {
                    highestReceivedSeq = seq;
                }

                while (buf.isReadable()) {
                    EncapsulatedPacket frame = EncapsulatedPacket.decode(buf);
                    handleFrame(frame);
                }
            }
        }

        private void handleFrame(EncapsulatedPacket frame) {
            if (frame.reliability >= RakNetConstants.RELIABILITY_RELIABLE
                    && frame.reliability != 5
                    && frame.messageIndex >= 0) {
                if (!markSeenMessageIndex(frame.messageIndex)) {
                    return;
                }
            }

            byte[] complete = frame.payload;
            if (frame.hasSplit) {
                SplitBuffer assembly = splitAssemblies.computeIfAbsent(
                        frame.splitId, id -> new SplitBuffer(frame.splitCount));
                complete = assembly.addPart(frame.splitIndex, frame.payload);
                if (complete == null) {
                    return;
                }
                splitAssemblies.remove(frame.splitId);
            }
            if (complete.length == 0) {
                return;
            }

            if (frame.reliability == RakNetConstants.RELIABILITY_RELIABLE_ORDERED
                    && frame.orderIndex >= 0) {
                OrderedChannelState chState = orderedChannels.computeIfAbsent(
                        frame.orderChannel, k -> new OrderedChannelState());
                int diff = seqDiff24(frame.orderIndex, chState.expectedOrderIndex);
                if (diff < 0) {
                    return;
                }
                if (diff == 0) {
                    dispatchOrderedCompletePayload(complete);
                    chState.expectedOrderIndex = (chState.expectedOrderIndex + 1) & 0xFFFFFF;
                    drainOrderedChannel(chState);
                } else if (diff < 4096) {
                    chState.pending.putIfAbsent(frame.orderIndex,
                            new OrderedPendingFrame(frame.orderIndex, complete, System.currentTimeMillis()));
                }
                return;
            }

            dispatchOrderedCompletePayload(complete);
        }

        private boolean markSeenMessageIndex(int msgIdx) {
            if (!seenMessageIndices.add(msgIdx)) {
                return false;
            }
            seenMessageOrder.addLast(msgIdx);
            while (seenMessageOrder.size() > 8192) {
                Integer old = seenMessageOrder.pollFirst();
                if (old != null) {
                    seenMessageIndices.remove(old);
                }
            }
            return true;
        }

        @Override
        public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
            LOG.error("RakNet UDP exception: {}", cause.getMessage());
            close("RakNet transport error: " + cause.getMessage());
        }
    }

    private void drainOrderedChannel(OrderedChannelState chState) {
        while (true) {
            OrderedPendingFrame next = chState.pending.remove(chState.expectedOrderIndex);
            if (next == null) {
                break;
            }
            dispatchOrderedCompletePayload(next.payload());
            chState.expectedOrderIndex = (chState.expectedOrderIndex + 1) & 0xFFFFFF;
        }
    }

    private void dispatchOrderedCompletePayload(byte[] complete) {
        if (complete.length == 0) {
            return;
        }
        int innerId = complete[0] & 0xFF;
        if (innerId == RakNetConstants.ID_CONNECTION_REQUEST_ACCEPTED && state == State.CONNECTING) {
            ByteBuf in = Unpooled.wrappedBuffer(complete, 1, complete.length - 1);
            try {
                skipAddress(in);
                in.readUnsignedShort();
                for (int i = 0; i < 10 && in.readableBytes() >= 7; i++) {
                    skipAddress(in);
                }
                long pingTime = in.readableBytes() >= 8 ? in.readLong() : System.currentTimeMillis();
                sendClientHandshake(pingTime);
                state = State.CONNECTED;
                connectedFuture.complete(null);
            } finally {
                in.release();
            }
            return;
        }

        if (innerId == RakNetConstants.ID_CONNECTED_PING) {
            ByteBuf in = Unpooled.wrappedBuffer(complete, 1, complete.length - 1);
            try {
                long t = in.readLong();
                ByteBuf pong = Unpooled.buffer(17);
                try {
                    pong.writeByte(RakNetConstants.ID_CONNECTED_PONG);
                    pong.writeLong(t);
                    pong.writeLong(System.currentTimeMillis());
                    byte[] raw = new byte[pong.readableBytes()];
                    pong.readBytes(raw);
                    sendEncapsulated(raw, RakNetConstants.RELIABILITY_UNRELIABLE, 0, false);
                } finally {
                    pong.release();
                }
            } finally {
                in.release();
            }
            return;
        }

        if (innerId == RakNetConstants.ID_DISCONNECTION_NOTIFICATION) {
            close("Remote MCPE server closed connection");
            return;
        }

        // Detect 0x8E (0.14.x p70) vs 0xFE (0.15.x p84) wrapper byte
        int offset = 0;
        if (innerId == RakNetConstants.PE_014_WRAPPER_BYTE || innerId == RakNetConstants.PE_015_WRAPPER_BYTE) {
            PeProtocolVersion detected = PeProtocolVersion.fromWrapperByte(innerId);
            if (autoDetectWrapper && detected != activeVersion) {
                activeVersion = detected;
                if (versionDetectedConsumer != null) {
                    versionDetectedConsumer.accept(detected);
                }
            }
            offset = 1;
        }
        if (offset >= complete.length) {
            return;
        }
        int mcpePacketId = complete[offset] & 0xFF;
        final long ticket = nextBatchTicket.getAndIncrement();
        if (PePacketIds.isBatchPacket(activeVersion, mcpePacketId)) {
            decodeBatchPacketAsync(ticket, complete, offset + 1);
        } else {
            byte[] single = Arrays.copyOfRange(complete, offset, complete.length);
            completedOrderedPayloads.put(ticket, Collections.singletonList(single));
            drainCompletedOrderedPayloads();
        }
    }

    private void decodeBatchPacketAsync(long ticket, byte[] data, int offset) {
        if (data.length - offset < 4) {
            completedOrderedPayloads.put(ticket, Collections.emptyList());
            drainCompletedOrderedPayloads();
            return;
        }
        int compressedLen = ((data[offset] & 0xFF) << 24)
                | ((data[offset + 1] & 0xFF) << 16)
                | ((data[offset + 2] & 0xFF) << 8)
                | (data[offset + 3] & 0xFF);
        int payloadStart = offset + 4;
        int available = Math.min(compressedLen, data.length - payloadStart);
        if (available <= 0) {
            completedOrderedPayloads.put(ticket, Collections.emptyList());
            drainCompletedOrderedPayloads();
            return;
        }

        computeExecutor.execute(() -> {
            if (closed.get()) {
                completedOrderedPayloads.put(ticket, Collections.emptyList());
                drainCompletedOrderedPayloads();
                return;
            }
            List<byte[]> decodedPackets = new ArrayList<>();
            try {
                Inflater inflater = THREAD_INFLATER.get();
                inflater.reset();
                byte[] inflated;
                inflater.setInput(data, payloadStart, available);
                byte[] chunk = new byte[16384];
                ByteBuf out = Unpooled.buffer(32768);
                try {
                    while (!inflater.finished()) {
                        int n = inflater.inflate(chunk);
                        if (n == 0) {
                            if (inflater.needsInput() || inflater.needsDictionary()) {
                                break;
                            }
                        } else {
                            out.writeBytes(chunk, 0, n);
                        }
                    }
                    inflated = new byte[out.readableBytes()];
                    out.readBytes(inflated);
                } finally {
                    out.release();
                }

                int pos = 0;
                while (pos + 4 <= inflated.length) {
                    int pkLen = ((inflated[pos] & 0xFF) << 24)
                            | ((inflated[pos + 1] & 0xFF) << 16)
                            | ((inflated[pos + 2] & 0xFF) << 8)
                            | (inflated[pos + 3] & 0xFF);
                    pos += 4;
                    if (pkLen <= 0 || pos + pkLen > inflated.length) {
                        break;
                    }
                    decodedPackets.add(Arrays.copyOfRange(inflated, pos, pos + pkLen));
                    pos += pkLen;
                }
            } catch (DataFormatException e) {
                LOG.warn("Failed to inflate MCPE BatchPacket: {}", e.getMessage());
            } finally {
                completedOrderedPayloads.put(ticket, decodedPackets);
                drainCompletedOrderedPayloads();
            }
        });
    }

    private void drainCompletedOrderedPayloads() {
        synchronized (deliveryLock) {
            while (!closed.get()) {
                List<byte[]> packets = completedOrderedPayloads.remove(nextDeliverTicket);
                if (packets == null) {
                    break;
                }
                nextDeliverTicket++;
                for (byte[] pktBytes : packets) {
                    if (pktBytes.length == 0) {
                        continue;
                    }
                    ByteBuf single = Unpooled.wrappedBuffer(pktBytes);
                    try {
                        gamePacketConsumer.accept(single);
                    } finally {
                        single.release();
                    }
                }
            }
        }
    }

    private static int seqDiff24(int a, int b) {
        int diff = (a - b) & 0xFFFFFF;
        return (diff & 0x800000) != 0 ? (diff - 0x1000000) : diff;
    }

    private static final class SplitBuffer {
        final long createdAt = System.currentTimeMillis();
        final byte[][] parts;
        int receivedCount = 0;

        SplitBuffer(int totalParts) {
            this.parts = new byte[totalParts][];
        }

        synchronized byte[] addPart(int index, byte[] data) {
            if (index < 0 || index >= parts.length || parts[index] != null) {
                return null;
            }
            parts[index] = data;
            receivedCount++;
            if (receivedCount < parts.length) {
                return null;
            }
            int totalSize = 0;
            for (byte[] p : parts) {
                totalSize += p.length;
            }
            byte[] merged = new byte[totalSize];
            int cursor = 0;
            for (byte[] p : parts) {
                System.arraycopy(p, 0, merged, cursor, p.length);
                cursor += p.length;
            }
            return merged;
        }
    }
}
