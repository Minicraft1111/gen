package com.mcpebridge.config;

import com.mcpebridge.protocol.pe.PeProtocolVersion;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * Immutable multi-core runtime configuration for the Java 1.8.8 <-> MCPE 0.14.x–0.15.10 proxy.
 */
public record ProxyConfig(
        String bindHost,
        int bindPort,
        String targetHost,
        int targetPort,
        String targetVersion,
        int targetProtocolOverride,
        int workerThreads,
        int compressionThreshold,
        int viewDistance,
        String motd,
        int maxPlayers,
        int connectTimeoutMs,
        int readTimeoutSeconds
) {
    public boolean isAutoNegotiateVersion() {
        return PeProtocolVersion.parseExplicit(targetVersion) == null;
    }

    public PeProtocolVersion initialPeVersion() {
        PeProtocolVersion explicit = PeProtocolVersion.parseExplicit(targetVersion);
        return explicit != null ? explicit : PeProtocolVersion.MCPE_0_14;
    }

    public int resolvePeProtocolNumber(PeProtocolVersion version) {
        if (targetProtocolOverride > 0) {
            return targetProtocolOverride;
        }
        return version.defaultProtocol();
    }

    public static ProxyConfig load(String[] args) {
        Properties props = new Properties();
        Path file = Path.of("proxy.properties");
        if (Files.exists(file)) {
            try (InputStream in = Files.newInputStream(file)) {
                props.load(in);
            } catch (IOException ignored) {
                // Fall back to defaults + CLI flags
            }
        }

        int defaultWorkers = Math.max(2, Runtime.getRuntime().availableProcessors());
        String bindHost = props.getProperty("bind.host", "0.0.0.0");
        int bindPort = Integer.parseInt(props.getProperty("bind.port", "25565"));
        String targetHost = props.getProperty("target.host", "127.0.0.1");
        int targetPort = Integer.parseInt(props.getProperty("target.port", "19132"));
        String targetVersion = props.getProperty("target.version", "0.14.3");
        int targetProtocolOverride = Integer.parseInt(props.getProperty("target.protocol", "0"));
        int workerThreads = Math.max(2, Integer.parseInt(props.getProperty("worker.threads", String.valueOf(defaultWorkers))));
        int compressionThreshold = Integer.parseInt(props.getProperty("compression.threshold", "256"));
        int viewDistance = Integer.parseInt(props.getProperty("view.distance", "8"));
        String motd = props.getProperty("motd", "MCPE 0.14.3 Multi-Core Bridge");
        int maxPlayers = Integer.parseInt(props.getProperty("max.players", "20"));
        int connectTimeoutMs = Integer.parseInt(props.getProperty("connect.timeout.ms", "8000"));
        int readTimeoutSeconds = Integer.parseInt(props.getProperty("read.timeout.seconds", "30"));

        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--bind-host" -> bindHost = args[++i];
                case "--bind-port" -> bindPort = Integer.parseInt(args[++i]);
                case "--target-host" -> targetHost = args[++i];
                case "--target-port" -> targetPort = Integer.parseInt(args[++i]);
                case "--pe-version" -> targetVersion = args[++i];
                case "--pe-protocol" -> targetProtocolOverride = Integer.parseInt(args[++i]);
                case "--workers" -> workerThreads = Math.max(2, Integer.parseInt(args[++i]));
                case "--view-distance" -> viewDistance = Integer.parseInt(args[++i]);
                case "--compression" -> compressionThreshold = Integer.parseInt(args[++i]);
                case "--motd" -> motd = args[++i];
                default -> { }
            }
        }

        return new ProxyConfig(
                bindHost,
                bindPort,
                targetHost,
                targetPort,
                targetVersion,
                targetProtocolOverride,
                workerThreads,
                compressionThreshold,
                viewDistance,
                motd,
                maxPlayers,
                connectTimeoutMs,
                readTimeoutSeconds
        );
    }
}
