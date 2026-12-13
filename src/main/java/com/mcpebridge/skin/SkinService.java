package com.mcpebridge.skin;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Bidirectional Java 1.8.8 <-> MCPE 0.14.3 Skin Service:
 *   - Runs HTTP lookups and serialized MineSkin uploads on dedicated daemon pools
 *     so RakNet Zlib batching and chunk translation pools are never blocked.
 *   - Persists resolved Mojang & MineSkin signed profiles to disk across restarts
 *     to avoid repeated uploads and rate-limit storms.
 *   - Validates Mojang texture Base64 & signature bounds before caching or sending to Java 1.8.8.
 */
public final class SkinService {

    private static final Logger LOG = LoggerFactory.getLogger(SkinService.class);
    private static final long MEMORY_CACHE_TTL_MS = 30 * 60 * 1000L;
    private static final long DISK_CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000L;
    private static final long NEGATIVE_COOLDOWN_MS = 30_000L;
    private static final int MAX_DISK_ENTRIES = 2000;
    private static final int MAX_TEXTURE_VALUE_LEN = 16384;
    private static final int MAX_TEXTURE_SIG_LEN = 2048;

    private static final Pattern VALID_MC_NAME = Pattern.compile("^[A-Za-z0-9_]{3,16}$");
    private static final Pattern MC_COLOR_PATTERN = Pattern.compile("(?i)\\u00A7[0-9A-FK-OR]");
    private static final Pattern MC_NAME_TOKEN = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final byte[] OPAQUE_STEVE_RGBA = buildOpaqueSteveRgba();

    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(2500))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final AtomicInteger LOOKUP_THREAD_SEQ = new AtomicInteger(1);
    private static final ExecutorService SKIN_LOOKUP_EXECUTOR = Executors.newFixedThreadPool(3, r -> {
        Thread t = new Thread(r, "pe-skin-lookup-" + LOOKUP_THREAD_SEQ.getAndIncrement());
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService MINESKIN_QUEUE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pe-mineskin-queue");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService DISK_IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "pe-skin-disk-cache");
        t.setDaemon(true);
        return t;
    });

    public record SkinProfile(
            String cleanName,
            String mojangTextureValue,
            String mojangTextureSignature,
            String peSkinId,
            byte[] peSkinData
    ) {
        public boolean hasMojangTextures() {
            return isValidTexturePayload(mojangTextureValue, mojangTextureSignature);
        }
    }

    private record CacheEntry(SkinProfile profile, long expiresAtMs) {
    }

    private static final Map<String, CacheEntry> NAME_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, CacheEntry> SKIN_HASH_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Long> NEGATIVE_COOLDOWNS = new ConcurrentHashMap<>();
    private static final Map<String, CompletableFuture<SkinProfile>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final Object DISK_LOCK = new Object();

    private static volatile Path diskCachePath = resolveDefaultCachePath();
    private static volatile boolean diskLoaded = false;
    private static volatile boolean diskSaveDirty = false;
    private static volatile long nextMineSkinAllowedMs = 0L;

    private SkinService() {
    }

    private static Path resolveDefaultCachePath() {
        String explicit = System.getProperty("mcpebridge.skinCachePath");
        if (explicit != null && !explicit.isBlank()) {
            return Path.of(explicit.trim());
        }
        return Path.of(System.getProperty("user.home", "."), ".mcpe-bridge-cache", "skins-v1.json");
    }

    public static void setDiskCacheFileForTest(Path path) {
        synchronized (DISK_LOCK) {
            diskCachePath = path != null ? path : resolveDefaultCachePath();
            diskLoaded = false;
            diskSaveDirty = false;
        }
        clearInMemoryCachesForTest();
    }

    public static void clearInMemoryCachesForTest() {
        NAME_CACHE.clear();
        SKIN_HASH_CACHE.clear();
        NEGATIVE_COOLDOWNS.clear();
        IN_FLIGHT.clear();
        nextMineSkinAllowedMs = 0L;
    }

    public static void seedSignedSkinForTest(String rawName, byte[] peSkinData, SkinProfile profile) {
        ensureDiskLoaded();
        long expires = System.currentTimeMillis() + DISK_CACHE_TTL_MS;
        String clean = extractMojangLookupName(rawName);
        if (clean != null && profile != null && profile.hasMojangTextures()) {
            NAME_CACHE.put(clean.toLowerCase(), new CacheEntry(profile, expires));
        }
        if (isRenderableMcpeSkin(peSkinData) && profile != null && profile.hasMojangTextures()) {
            SKIN_HASH_CACHE.put(sha256Hex(peSkinData), new CacheEntry(profile, expires));
        }
        saveDiskCacheSync();
    }

    public static void flushDiskCacheForTest() {
        saveDiskCacheSync();
    }

    public static byte[] createOpaqueSteveRgba() {
        return Arrays.copyOf(OPAQUE_STEVE_RGBA, OPAQUE_STEVE_RGBA.length);
    }

    public static boolean isRenderableMcpeSkin(byte[] rgba) {
        return rgba != null && isValidMcpeSkinLength(rgba.length) && hasVisiblePixels(rgba);
    }

    public static boolean isValidTexturePayload(String textureValue, String textureSignature) {
        if (textureValue == null || textureValue.isEmpty() || textureValue.length() > MAX_TEXTURE_VALUE_LEN) {
            return false;
        }
        if (textureSignature == null || textureSignature.isEmpty() || textureSignature.length() > MAX_TEXTURE_SIG_LEN) {
            return false;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(textureValue);
            String json = new String(decoded, StandardCharsets.UTF_8);
            JsonElement parsed = JsonParser.parseString(json);
            return parsed.isJsonObject() && parsed.getAsJsonObject().has("textures");
        } catch (Exception ignored) {
            return false;
        }
    }

    public static SkinProfile offlineFallback(String name) {
        String clean = extractMojangLookupName(name);
        return new SkinProfile(
                clean != null ? clean : "Player",
                null,
                null,
                "Standard_Custom",
                createOpaqueSteveRgba()
        );
    }

    /**
     * Strips MCPE formatting codes and rank prefixes (e.g. "§c[Admin] Steve_01" -> "Steve_01")
     * so Mojang lookups succeed for ranked MCPE display names.
     */
    public static String extractMojangLookupName(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String stripped = MC_COLOR_PATTERN.matcher(raw).replaceAll("").trim();
        if (VALID_MC_NAME.matcher(stripped).matches()) {
            return stripped;
        }
        String withoutBrackets = stripped.replaceAll("\\[[^\\]]*\\]|\\([^)]*\\)|<[^>]*>", " ").trim();
        Matcher m = MC_NAME_TOKEN.matcher(withoutBrackets);
        String lastMatch = null;
        while (m.find()) {
            lastMatch = m.group();
        }
        if (lastMatch != null) {
            return lastMatch;
        }
        Matcher fallback = MC_NAME_TOKEN.matcher(stripped);
        while (fallback.find()) {
            lastMatch = fallback.group();
        }
        return lastMatch;
    }

    public static SkinProfile getCached(String rawName) {
        ensureDiskLoaded();
        String cleanName = extractMojangLookupName(rawName);
        if (cleanName == null) {
            return null;
        }
        CacheEntry entry = NAME_CACHE.get(cleanName.toLowerCase());
        if (entry != null && entry.expiresAtMs() > System.currentTimeMillis()) {
            return entry.profile();
        }
        return null;
    }

    public static SkinProfile getCachedBySkinData(byte[] peSkinData) {
        ensureDiskLoaded();
        if (!isRenderableMcpeSkin(peSkinData)) {
            return null;
        }
        CacheEntry entry = SKIN_HASH_CACHE.get(sha256Hex(peSkinData));
        if (entry != null && entry.expiresAtMs() > System.currentTimeMillis()) {
            return entry.profile();
        }
        return null;
    }

    public static CompletableFuture<SkinProfile> resolveAsync(String rawName, ExecutorService ignoredCallerPool) {
        ensureDiskLoaded();
        String cleanName = extractMojangLookupName(rawName);
        if (cleanName == null) {
            return CompletableFuture.completedFuture(offlineFallback(rawName));
        }
        String key = "name:" + cleanName.toLowerCase();
        CacheEntry cached = NAME_CACHE.get(cleanName.toLowerCase());
        if (cached != null && cached.expiresAtMs() > System.currentTimeMillis()) {
            return CompletableFuture.completedFuture(cached.profile());
        }
        Long negUntil = NEGATIVE_COOLDOWNS.get(key);
        if (negUntil != null && negUntil > System.currentTimeMillis()) {
            return CompletableFuture.completedFuture(offlineFallback(cleanName));
        }

        return IN_FLIGHT.computeIfAbsent(key, k -> CompletableFuture.supplyAsync(() -> {
            try {
                SkinProfile resolved = fetchFromMojang(cleanName);
                if (resolved.hasMojangTextures()) {
                    NAME_CACHE.put(cleanName.toLowerCase(),
                            new CacheEntry(resolved, System.currentTimeMillis() + DISK_CACHE_TTL_MS));
                    NEGATIVE_COOLDOWNS.remove(k);
                    scheduleDiskSave();
                } else {
                    NEGATIVE_COOLDOWNS.put(k, System.currentTimeMillis() + NEGATIVE_COOLDOWN_MS);
                }
                return resolved;
            } catch (Exception e) {
                LOG.debug("Mojang skin lookup skipped for {}: {}", cleanName, e.getMessage());
                NEGATIVE_COOLDOWNS.put(k, System.currentTimeMillis() + NEGATIVE_COOLDOWN_MS);
                return offlineFallback(cleanName);
            } finally {
                IN_FLIGHT.remove(k);
            }
        }, SKIN_LOOKUP_EXECUTOR));
    }

    /**
     * Resolves a Java-renderable Mojang-signed texture for an MCPE player or NPC:
     * 1. Checks persistent + in-memory caches by pixel SHA-256 and clean username.
     * 2. Looks up Mojang profile asynchronously on SKIN_LOOKUP_EXECUTOR (never blocking compute workers).
     * 3. Queues custom non-blank PE RGBA skins cleanly onto the serial rate-limited MINESKIN_QUEUE_EXECUTOR.
     */
    public static CompletableFuture<SkinProfile> resolvePePlayerSkinAsync(
            String rawName,
            String peSkinId,
            byte[] peSkinData,
            ExecutorService ignoredCallerPool
    ) {
        ensureDiskLoaded();
        String cleanName = extractMojangLookupName(rawName);
        boolean renderableSkin = isRenderableMcpeSkin(peSkinData);
        String skinHash = renderableSkin ? sha256Hex(peSkinData) : null;

        if (skinHash != null) {
            CacheEntry byHash = SKIN_HASH_CACHE.get(skinHash);
            if (byHash != null && byHash.expiresAtMs() > System.currentTimeMillis() && byHash.profile().hasMojangTextures()) {
                return CompletableFuture.completedFuture(byHash.profile());
            }
        }
        if (cleanName != null) {
            CacheEntry byName = NAME_CACHE.get(cleanName.toLowerCase());
            if (byName != null && byName.expiresAtMs() > System.currentTimeMillis() && byName.profile().hasMojangTextures()) {
                return CompletableFuture.completedFuture(byName.profile());
            }
        }

        String flightKey = skinHash != null
                ? ("hash:" + skinHash)
                : ("name:" + (cleanName != null ? cleanName.toLowerCase() : "anon"));

        Long negUntil = NEGATIVE_COOLDOWNS.get(flightKey);
        if (negUntil != null && negUntil > System.currentTimeMillis()) {
            return CompletableFuture.completedFuture(offlineFallback(cleanName));
        }

        return IN_FLIGHT.computeIfAbsent(flightKey, k -> CompletableFuture.supplyAsync(() -> {
            // 1. Try Mojang username lookup first if clean username exists and not recently negative-cached
            if (cleanName != null) {
                String nameNegKey = "name:" + cleanName.toLowerCase();
                Long nameNegUntil = NEGATIVE_COOLDOWNS.get(nameNegKey);
                if (nameNegUntil == null || nameNegUntil <= System.currentTimeMillis()) {
                    try {
                        SkinProfile mojang = fetchFromMojang(cleanName);
                        if (mojang.hasMojangTextures()) {
                            NAME_CACHE.put(cleanName.toLowerCase(),
                                    new CacheEntry(mojang, System.currentTimeMillis() + DISK_CACHE_TTL_MS));
                            if (skinHash != null) {
                                SKIN_HASH_CACHE.put(skinHash,
                                        new CacheEntry(mojang, System.currentTimeMillis() + DISK_CACHE_TTL_MS));
                            }
                            NEGATIVE_COOLDOWNS.remove(nameNegKey);
                            NEGATIVE_COOLDOWNS.remove(flightKey);
                            scheduleDiskSave();
                            return mojang;
                        }
                        NEGATIVE_COOLDOWNS.put(nameNegKey, System.currentTimeMillis() + NEGATIVE_COOLDOWN_MS);
                    } catch (Exception ignored) {
                        NEGATIVE_COOLDOWNS.put(nameNegKey, System.currentTimeMillis() + NEGATIVE_COOLDOWN_MS);
                    }
                }
            }
            return null;
        }, SKIN_LOOKUP_EXECUTOR).thenCompose(mojangHit -> {
            if (mojangHit != null && mojangHit.hasMojangTextures()) {
                return CompletableFuture.completedFuture(mojangHit);
            }
            if (skinHash == null) {
                return CompletableFuture.completedFuture(offlineFallback(cleanName));
            }
            byte[] skinCopy = Arrays.copyOf(peSkinData, peSkinData.length);
            return CompletableFuture.supplyAsync(() -> {
                // Re-check cache once queued task gets its turn
                CacheEntry raced = SKIN_HASH_CACHE.get(skinHash);
                if (raced != null && raced.expiresAtMs() > System.currentTimeMillis() && raced.profile().hasMojangTextures()) {
                    return raced.profile();
                }
                try {
                    boolean slim = peSkinId != null && peSkinId.toLowerCase().contains("slim");
                    byte[] png = mcpeRgbaToPng(skinCopy);
                    if (png != null) {
                        SkinProfile signed = signPngWithMineSkin(
                                cleanName != null ? cleanName : "PEPlayer",
                                slim,
                                png,
                                peSkinId,
                                skinCopy
                        );
                        if (signed != null && signed.hasMojangTextures()) {
                            SKIN_HASH_CACHE.put(skinHash,
                                    new CacheEntry(signed, System.currentTimeMillis() + DISK_CACHE_TTL_MS));
                            NEGATIVE_COOLDOWNS.remove(flightKey);
                            scheduleDiskSave();
                            return signed;
                        }
                    }
                } catch (Exception e) {
                    LOG.debug("MineSkin custom PE skin sign skipped for {}: {}", rawName, e.getMessage());
                }
                NEGATIVE_COOLDOWNS.put(flightKey, System.currentTimeMillis() + NEGATIVE_COOLDOWN_MS);
                return offlineFallback(cleanName);
            }, MINESKIN_QUEUE_EXECUTOR);
        }).whenComplete((r, err) -> IN_FLIGHT.remove(flightKey)));
    }

    private static SkinProfile fetchFromMojang(String username) throws IOException, InterruptedException {
        String uuidResp = httpGetString("https://api.mojang.com/users/profiles/minecraft/" + username, 2000);
        if (uuidResp == null || uuidResp.isBlank()) {
            return offlineFallback(username);
        }
        JsonObject uuidJson = JsonParser.parseString(uuidResp).getAsJsonObject();
        if (!uuidJson.has("id")) {
            return offlineFallback(username);
        }
        String mojangId = uuidJson.get("id").getAsString();

        String profileResp = httpGetString(
                "https://sessionserver.mojang.com/session/minecraft/profile/" + mojangId + "?unsigned=false",
                2200
        );
        if (profileResp == null || profileResp.isBlank()) {
            return offlineFallback(username);
        }

        JsonObject profileJson = JsonParser.parseString(profileResp).getAsJsonObject();
        JsonArray properties = profileJson.getAsJsonArray("properties");
        if (properties == null) {
            return offlineFallback(username);
        }

        String texValue = null;
        String texSignature = null;
        for (JsonElement elem : properties) {
            JsonObject prop = elem.getAsJsonObject();
            if ("textures".equals(prop.get("name").getAsString())) {
                texValue = prop.get("value").getAsString();
                texSignature = prop.has("signature") ? prop.get("signature").getAsString() : "";
                break;
            }
        }
        if (!isValidTexturePayload(texValue, texSignature)) {
            return offlineFallback(username);
        }

        String decodedJsonStr = new String(Base64.getDecoder().decode(texValue), StandardCharsets.UTF_8);
        JsonObject decoded = JsonParser.parseString(decodedJsonStr).getAsJsonObject();
        String skinUrl = null;
        String skinId = "Standard_Custom";

        if (decoded.has("textures")) {
            JsonObject textures = decoded.getAsJsonObject("textures");
            if (textures.has("SKIN")) {
                JsonObject skinObj = textures.getAsJsonObject("SKIN");
                if (skinObj.has("url")) {
                    skinUrl = skinObj.get("url").getAsString();
                }
                if (skinObj.has("metadata")) {
                    JsonObject meta = skinObj.getAsJsonObject("metadata");
                    if (meta.has("model") && "slim".equalsIgnoreCase(meta.get("model").getAsString())) {
                        skinId = "Standard_CustomSlim";
                    }
                }
            }
        }

        byte[] peRgba = createOpaqueSteveRgba();
        if (skinUrl != null && !skinUrl.isEmpty()) {
            byte[] pngBytes = httpGetBytes(skinUrl, 2500);
            if (pngBytes != null && pngBytes.length > 0) {
                byte[] converted = pngToMcpeRgba(pngBytes);
                if (converted != null) {
                    peRgba = converted;
                }
            }
        }

        return new SkinProfile(username, texValue, texSignature, skinId, peRgba);
    }

    private static SkinProfile signPngWithMineSkin(
            String labelName,
            boolean slim,
            byte[] pngBytes,
            String peSkinId,
            byte[] peSkinData
    ) throws IOException, InterruptedException {
        for (int attempt = 0; attempt < 3; attempt++) {
            long waitMs = nextMineSkinAllowedMs - System.currentTimeMillis();
            if (waitMs > 0) {
                Thread.sleep(Math.min(waitMs, 5000L));
            }
            String boundary = "----McpeBridgeBoundary" + System.nanoTime();
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            writeMultipartField(body, boundary, "visibility", "1");
            writeMultipartField(body, boundary, "variant", slim ? "slim" : "classic");
            body.write(("--" + boundary + "\r\n"
                    + "Content-Disposition: form-data; name=\"file\"; filename=\"skin.png\"\r\n"
                    + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(pngBytes);
            body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.mineskin.org/generate/upload"))
                    .timeout(Duration.ofMillis(5000))
                    .header("User-Agent", "PE-Java-Bridge/1.0")
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                    .build();

            HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            nextMineSkinAllowedMs = System.currentTimeMillis() + 650L;

            if (resp.statusCode() == 429) {
                long retryDelayMs = 1500L << attempt;
                String retryHeader = resp.headers().firstValue("Retry-After").orElse(null);
                if (retryHeader != null) {
                    try {
                        retryDelayMs = Math.max(retryDelayMs, Math.min(8000L, Long.parseLong(retryHeader.trim()) * 1000L));
                    } catch (NumberFormatException ignored) {
                    }
                }
                nextMineSkinAllowedMs = System.currentTimeMillis() + retryDelayMs;
                continue;
            }
            if (resp.statusCode() >= 500 && attempt < 2) {
                nextMineSkinAllowedMs = System.currentTimeMillis() + 1000L;
                continue;
            }
            if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
                return null;
            }
            JsonObject root = JsonParser.parseString(resp.body()).getAsJsonObject();
            if (root.has("nextRequest") && root.get("nextRequest").isJsonPrimitive()) {
                long nextMs = root.get("nextRequest").getAsLong() * 1000L;
                if (nextMs > System.currentTimeMillis()) {
                    nextMineSkinAllowedMs = Math.min(nextMs, System.currentTimeMillis() + 5000L);
                }
            }
            if (!root.has("data")) {
                return null;
            }
            JsonObject data = root.getAsJsonObject("data");
            if (!data.has("texture")) {
                return null;
            }
            JsonObject tex = data.getAsJsonObject("texture");
            String value = tex.has("value") ? tex.get("value").getAsString() : null;
            String signature = tex.has("signature") ? tex.get("signature").getAsString() : null;
            if (!isValidTexturePayload(value, signature)) {
                return null;
            }
            return new SkinProfile(
                    labelName,
                    value,
                    signature,
                    (peSkinId != null && !peSkinId.isEmpty()) ? peSkinId : (slim ? "Standard_CustomSlim" : "Standard_Custom"),
                    peSkinData
            );
        }
        return null;
    }

    private static void ensureDiskLoaded() {
        if (diskLoaded) {
            return;
        }
        synchronized (DISK_LOCK) {
            if (diskLoaded) {
                return;
            }
            diskLoaded = true;
            Path path = diskCachePath;
            if (path == null || !Files.exists(path)) {
                return;
            }
            try {
                String raw = Files.readString(path, StandardCharsets.UTF_8);
                if (raw.isBlank()) {
                    return;
                }
                JsonObject root = JsonParser.parseString(raw).getAsJsonObject();
                long now = System.currentTimeMillis();
                if (root.has("names") && root.get("names").isJsonObject()) {
                    loadMapFromJson(root.getAsJsonObject("names"), NAME_CACHE, now);
                }
                if (root.has("hashes") && root.get("hashes").isJsonObject()) {
                    loadMapFromJson(root.getAsJsonObject("hashes"), SKIN_HASH_CACHE, now);
                }
            } catch (Exception e) {
                LOG.debug("Could not load persistent skin cache from {}: {}", path, e.getMessage());
            }
        }
    }

    private static void loadMapFromJson(JsonObject obj, Map<String, CacheEntry> target, long now) {
        for (Map.Entry<String, JsonElement> entry : obj.entrySet()) {
            if (!entry.getValue().isJsonObject()) {
                continue;
            }
            JsonObject item = entry.getValue().getAsJsonObject();
            long expiresAt = item.has("expiresAtMs") ? item.get("expiresAtMs").getAsLong() : 0L;
            if (expiresAt <= now) {
                continue;
            }
            String value = item.has("mojangTextureValue") ? item.get("mojangTextureValue").getAsString() : null;
            String sig = item.has("mojangTextureSignature") ? item.get("mojangTextureSignature").getAsString() : null;
            if (!isValidTexturePayload(value, sig)) {
                continue;
            }
            String cleanName = item.has("cleanName") ? item.get("cleanName").getAsString() : "Player";
            String peSkinId = item.has("peSkinId") ? item.get("peSkinId").getAsString() : "Standard_Custom";
            byte[] peData = createOpaqueSteveRgba();
            if (item.has("peSkinDataBase64")) {
                try {
                    byte[] decoded = Base64.getDecoder().decode(item.get("peSkinDataBase64").getAsString());
                    if (isRenderableMcpeSkin(decoded)) {
                        peData = decoded;
                    }
                } catch (Exception ignored) {
                }
            }
            target.putIfAbsent(entry.getKey(), new CacheEntry(
                    new SkinProfile(cleanName, value, sig, peSkinId, peData),
                    expiresAt
            ));
        }
    }

    private static void scheduleDiskSave() {
        diskSaveDirty = true;
        DISK_IO_EXECUTOR.execute(() -> {
            if (diskSaveDirty) {
                diskSaveDirty = false;
                saveDiskCacheSync();
            }
        });
    }

    private static void saveDiskCacheSync() {
        synchronized (DISK_LOCK) {
            Path path = diskCachePath;
            if (path == null) {
                return;
            }
            try {
                Path parent = path.getParent();
                if (parent != null) {
                    Files.createDirectories(parent);
                }
                long now = System.currentTimeMillis();
                JsonObject root = new JsonObject();
                root.add("names", serializeMapToJson(NAME_CACHE, now, false));
                root.add("hashes", serializeMapToJson(SKIN_HASH_CACHE, now, true));

                Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
                Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
                try {
                    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                LOG.debug("Could not persist skin cache to {}: {}", path, e.getMessage());
            }
        }
    }

    private static JsonObject serializeMapToJson(Map<String, CacheEntry> source, long now, boolean includeSkinBytes) {
        JsonObject out = new JsonObject();
        int count = 0;
        Iterator<Map.Entry<String, CacheEntry>> it = source.entrySet().iterator();
        while (it.hasNext() && count < MAX_DISK_ENTRIES) {
            Map.Entry<String, CacheEntry> entry = it.next();
            CacheEntry val = entry.getValue();
            if (val.expiresAtMs() <= now || !val.profile().hasMojangTextures()) {
                continue;
            }
            JsonObject obj = new JsonObject();
            obj.addProperty("cleanName", val.profile().cleanName());
            obj.addProperty("mojangTextureValue", val.profile().mojangTextureValue());
            obj.addProperty("mojangTextureSignature", val.profile().mojangTextureSignature());
            obj.addProperty("peSkinId", val.profile().peSkinId() != null ? val.profile().peSkinId() : "Standard_Custom");
            obj.addProperty("expiresAtMs", val.expiresAtMs());
            if (includeSkinBytes && isRenderableMcpeSkin(val.profile().peSkinData())) {
                obj.addProperty("peSkinDataBase64", Base64.getEncoder().encodeToString(val.profile().peSkinData()));
            }
            out.add(entry.getKey(), obj);
            count++;
        }
        return out;
    }

    private static void writeMultipartField(ByteArrayOutputStream out, String boundary, String name, String val) throws IOException {
        String part = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n"
                + val + "\r\n";
        out.write(part.getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] pngToMcpeRgba(byte[] pngBytes) throws IOException {
        BufferedImage img = ImageIO.read(new ByteArrayInputStream(pngBytes));
        if (img == null) {
            return null;
        }
        int w = img.getWidth();
        int h = img.getHeight();
        if (w != 64 || (h != 64 && h != 32)) {
            return null;
        }
        byte[] rgba = new byte[w * h * 4];
        int outIdx = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int argb = img.getRGB(x, y);
                rgba[outIdx++] = (byte) ((argb >>> 16) & 0xFF);
                rgba[outIdx++] = (byte) ((argb >>> 8) & 0xFF);
                rgba[outIdx++] = (byte) (argb & 0xFF);
                rgba[outIdx++] = (byte) ((argb >>> 24) & 0xFF);
            }
        }
        return rgba;
    }

    public static byte[] mcpeRgbaToPng(byte[] rgba) throws IOException {
        if (rgba == null || !isValidMcpeSkinLength(rgba.length)) {
            return null;
        }
        int h = rgba.length == 64 * 64 * 4 ? 64 : 32;
        BufferedImage img = new BufferedImage(64, h, BufferedImage.TYPE_INT_ARGB);
        int idx = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < 64; x++) {
                int r = rgba[idx++] & 0xFF;
                int g = rgba[idx++] & 0xFF;
                int b = rgba[idx++] & 0xFF;
                int a = rgba[idx++] & 0xFF;
                int argb = (a << 24) | (r << 16) | (g << 8) | b;
                img.setRGB(x, y, argb);
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(2048);
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    private static boolean isValidMcpeSkinLength(int len) {
        return len == 64 * 32 * 4 || len == 64 * 64 * 4;
    }

    private static boolean hasVisiblePixels(byte[] rgba) {
        for (int i = 3; i < rgba.length; i += 4) {
            if ((rgba[i] & 0xFF) > 0) {
                return true;
            }
        }
        return false;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(bytes));
        } catch (Exception e) {
            return String.valueOf(Arrays.hashCode(bytes));
        }
    }

    private static String httpGetString(String urlStr, int timeoutMs) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(urlStr))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", "PE-Java-Bridge/1.0")
                .GET()
                .build();
        HttpResponse<String> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return resp.statusCode() == 200 ? resp.body() : null;
    }

    private static byte[] httpGetBytes(String urlStr, int timeoutMs) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(urlStr))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", "PE-Java-Bridge/1.0")
                .GET()
                .build();
        HttpResponse<byte[]> resp = HTTP_CLIENT.send(req, HttpResponse.BodyHandlers.ofByteArray());
        return resp.statusCode() == 200 ? resp.body() : null;
    }

    /**
     * Generates a valid opaque 64x32x4 classic Steve RGBA skin so MCPE servers & clients
     * render a solid visible player instead of all-zero transparent pixels.
     */
    private static byte[] buildOpaqueSteveRgba() {
        byte[] rgba = new byte[64 * 32 * 4];
        fillRect(rgba, 64, 0, 0, 32, 16, 0xC6, 0x92, 0x6F, 0xFF);
        fillRect(rgba, 64, 8, 0, 8, 8, 0x42, 0x2B, 0x1A, 0xFF);
        fillRect(rgba, 64, 0, 8, 32, 3, 0x42, 0x2B, 0x1A, 0xFF);
        fillRect(rgba, 64, 9, 12, 2, 1, 0xFF, 0xFF, 0xFF, 0xFF);
        fillRect(rgba, 64, 10, 12, 1, 1, 0x3B, 0x3F, 0xA8, 0xFF);
        fillRect(rgba, 64, 13, 12, 2, 1, 0xFF, 0xFF, 0xFF, 0xFF);
        fillRect(rgba, 64, 13, 12, 1, 1, 0x3B, 0x3F, 0xA8, 0xFF);
        fillRect(rgba, 64, 0, 16, 16, 16, 0x34, 0x49, 0x99, 0xFF);
        fillRect(rgba, 64, 16, 16, 24, 16, 0x14, 0x9E, 0xB8, 0xFF);
        fillRect(rgba, 64, 40, 16, 16, 8, 0x14, 0x9E, 0xB8, 0xFF);
        fillRect(rgba, 64, 40, 24, 16, 8, 0xC6, 0x92, 0x6F, 0xFF);
        return rgba;
    }

    private static void fillRect(byte[] rgba, int width, int x0, int y0, int w, int h, int r, int g, int b, int a) {
        for (int y = y0; y < y0 + h; y++) {
            for (int x = x0; x < x0 + w; x++) {
                int idx = (y * width + x) * 4;
                rgba[idx] = (byte) r;
                rgba[idx + 1] = (byte) g;
                rgba[idx + 2] = (byte) b;
                rgba[idx + 3] = (byte) a;
            }
        }
    }
}
