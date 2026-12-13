package com.mcpebridge;

import com.mcpebridge.config.ProxyConfig;
import com.mcpebridge.inventory.RecipeRegistry;
import com.mcpebridge.network.java.JavaCompressionCodec;
import com.mcpebridge.network.java.JavaPacketFrameDecoder;
import com.mcpebridge.network.java.JavaPacketFrameEncoder;
import com.mcpebridge.network.java.JavaServerHandler;
import com.mcpebridge.registry.BlockPaletteTranslator;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.buffer.PooledByteBufAllocator;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelOption;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.SocketChannel;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.timeout.ReadTimeoutHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Main multi-core entrypoint for the Minecraft Java Edition 1.8.8 (Protocol 47)
 * to Minecraft Pocket Edition 0.14.x–0.15.10 (Protocol 41..84 / RakNet 6–8) Proxy.
 */
public final class ProxyMain {

    static {
        // Prevent Netty PlatformDependent0 from calling deprecated sun.misc.Unsafe::allocateMemory on JDK 24+
        if (System.getProperty("io.netty.noUnsafe") == null) {
            System.setProperty("io.netty.noUnsafe", "true");
        }
    }

    private static final Logger LOG = LoggerFactory.getLogger(ProxyMain.class);

    public static void main(String[] args) throws InterruptedException {
        ProxyConfig config = ProxyConfig.load(args);
        BlockPaletteTranslator blockTranslator = BlockPaletteTranslator.createDefault();
        RecipeRegistry recipeRegistry = RecipeRegistry.createDefault();

        int workerCount = config.workerThreads();
        EventLoopGroup bossGroup = new NioEventLoopGroup(1);
        EventLoopGroup workerGroup = new NioEventLoopGroup(workerCount);
        AtomicInteger poolThreadIdx = new AtomicInteger(1);
        ExecutorService computeExecutor = Executors.newFixedThreadPool(workerCount, r -> {
            Thread t = new Thread(r, "pe-bridge-worker-" + poolThreadIdx.getAndIncrement());
            t.setDaemon(true);
            return t;
        });

        try {
            ServerBootstrap bootstrap = new ServerBootstrap();
            bootstrap.group(bossGroup, workerGroup)
                    .channel(NioServerSocketChannel.class)
                    .option(ChannelOption.SO_BACKLOG, 128)
                    .option(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .childOption(ChannelOption.TCP_NODELAY, true)
                    .childOption(ChannelOption.SO_KEEPALIVE, true)
                    .childOption(ChannelOption.ALLOCATOR, PooledByteBufAllocator.DEFAULT)
                    .childHandler(new ChannelInitializer<SocketChannel>() {
                        @Override
                        protected void initChannel(SocketChannel ch) {
                            ch.pipeline()
                                    .addLast("timeout", new ReadTimeoutHandler(config.readTimeoutSeconds(), TimeUnit.SECONDS))
                                    .addLast("frameDecoder", new JavaPacketFrameDecoder())
                                    .addLast("frameEncoder", new JavaPacketFrameEncoder())
                                    .addLast("compression", new JavaCompressionCodec())
                                    .addLast("handler", new JavaServerHandler(
                                            config, workerGroup, computeExecutor, blockTranslator, recipeRegistry));
                        }
                    });

            ChannelFuture bindFuture = bootstrap.bind(config.bindHost(), config.bindPort()).sync();
            LOG.info("PE-Java Bridge listening on {}:{} -> MCPE {}:{} [targetVersion={}, workers={} cores]",
                    config.bindHost(), config.bindPort(),
                    config.targetHost(), config.targetPort(),
                    config.targetVersion(), workerCount);

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                LOG.info("Shutting down Netty event loops and multi-core worker pool...");
                computeExecutor.shutdownNow();
                bossGroup.shutdownGracefully();
                workerGroup.shutdownGracefully();
            }, "proxy-shutdown"));

            bindFuture.channel().closeFuture().sync();
        } finally {
            computeExecutor.shutdownNow();
            bossGroup.shutdownGracefully().syncUninterruptibly();
            workerGroup.shutdownGracefully().syncUninterruptibly();
        }
    }
}
