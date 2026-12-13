# PE-Java Bridge (Java 1.8.8 -> MCPE 0.14.x–0.15.10 Multi-Core Proxy)

High-performance multi-core Netty & RakNet proxy bridging **Minecraft Java Edition 1.8.8 (Protocol 47)** clients to **Minecraft Pocket Edition 0.14.x (p70 / 0x8E) through 0.15.10 (p84 / 0xFE)** servers.

## Download Maven & Compile Locally

1. Install **Java 17+** (`java -version`) and **Apache Maven 3.8+** from [https://maven.apache.org/download.cgi](https://maven.apache.org/download.cgi).
2. Extract `pe-java-bridge-proxy.zip`, then compile and run:

```bash
mvn clean package
java -Dio.netty.noUnsafe=true -jar target/pe-java-bridge-1.0.0.jar \
  --bind-port 25565 \
  --target-host 91.196.32.177 \
  --target-port 19132 \
  --pe-version auto \
  --workers 8
```

CLI flags:
- `--pe-version auto|0.14|0.15` (`auto` negotiates `0.15.10` first and falls back to `0.14.x` automatically)
- `--pe-protocol <num>` (optional explicit protocol override, e.g. `70` or `84`)
- `--workers <cores>` (defaults to `Runtime.getRuntime().availableProcessors()` for parallel Netty I/O, chunk conversion, and Zlib batching)

## Multi-Core & Dual-Era Architecture

- `com.mcpebridge.ProxyMain`: Netty TCP server bootstrap with multi-threaded `NioEventLoopGroup`, dedicated fixed CPU worker pool (`computeExecutor`), and `PooledByteBufAllocator`.
- `com.mcpebridge.network.raknet.RakNetClient`: UDP RakNet client with protocol `6/7/8` fallback (`0x1A`), MTU split/reassembly, ACK/NACK recovery, dual `0x8E` (0.14.x) / `0xFE` (0.15.x) wrapper detection, and off-loaded parallel `BatchPacket` Zlib workers.
- `com.mcpebridge.protocol.pe.PeProtocolVersion` & `PePacketIds`: Complete dual-era wire ID mapping for MCPE `0.14.x` (`p70`) and `0.15.0–0.15.10` (`p84`), including JWT `LoginPacket` (`0x01`) encoding.
- `com.mcpebridge.chunk.ChunkTranslator`: Parallel-safe extraction of PE `FullChunkDataPacket` (`0xBF`/`0x34`) across `ORDER_COLUMNS`, `ORDER_LAYERED`, and paletted sub-chunks into Java 1.8.8 `0x21`.
- `com.mcpebridge.registry.BlockPaletteTranslator`: Version-aware block/item translation (`0.15.x` native Pistons `29/33/34`, `0.14.x` fallbacks).
- `com.mcpebridge.inventory.*`: Variable `2x2` / `3x3` shaped/shapeless crafting engine, NBT/metadata stripping, cursor tracking, and `0x32` Confirm Transaction synchronization.
