package moe.nekomc.resourcepack.pack;

import static org.junit.jupiter.api.Assertions.*;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import java.util.stream.IntStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import moe.nekomc.resourcepack.api.BuildResult;
import moe.nekomc.resourcepack.api.PackSource;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.api.ResourcePackService;
import moe.nekomc.resourcepack.command.CommandHost;
import moe.nekomc.resourcepack.command.CommandSenderRef;
import moe.nekomc.resourcepack.command.RpsCommand;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.core.EngineConfig;
import moe.nekomc.resourcepack.core.Hashing;
import moe.nekomc.resourcepack.core.PublicationStaging;
import moe.nekomc.resourcepack.core.SourceRegistry;
import moe.nekomc.resourcepack.core.StateStore;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.delivery.ChannelDelivery;
import moe.nekomc.resourcepack.delivery.PackDelivery;
import moe.nekomc.resourcepack.delivery.PackHttpServer;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import moe.nekomc.resourcepack.delivery.PackTarget;
import moe.nekomc.resourcepack.merge.RustPackServe;
import moe.nekomc.resourcepack.platform.ConfigSource;
import moe.nekomc.resourcepack.platform.PlayerRef;
import moe.nekomc.resourcepack.platform.Scheduler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class PackPublisherTest implements PackHost, PackDelivery, Scheduler, Host {
    @TempDir Path dir;
    private final SourceRegistry sources = new SourceRegistry();
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final HttpClient client = HttpClient.newHttpClient();
    private final PackPublisher publisher = new PackPublisher(this);
    private final RegisteredSources service = new RegisteredSources(this::registry, this);
    private RpsConfig config;
    private StateStore state;
    private PackHttpServer http;
    private UUID removed;
    private int notices;
    private RuntimeException publishError;
    private final Publication publication = new Publication();
    private CountDownLatch commitWindow;
    private String preparedUrl;
    private final List<Runnable> timers = new ArrayList<>();
    private final UUID online = UUID.randomUUID();
    private final Logger log = Logger.getAnonymousLogger();

    @BeforeEach
    void start() throws IOException {
        config = RpsConfig.load(settings(Map.of()), dir, null);
        state = new StateStore(dir.resolve("state.json"));
        Path output = Files.createDirectories(config.outputDir());
        Files.writeString(output.resolve("merged.zip"), "stale");
        startHttp();
    }

    private void startHttp() throws IOException {
        http = new PackHttpServer(config.outputDir().resolve("merged.zip"), "localhost", 0,
                config.deliveryHttpPath(), 8, 0, config.serveBeforeReady());
        http.start();
    }

    private ConfigSource settings(Map<String, Object> values) {
        return (ConfigSource) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ConfigSource.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getMapList" -> List.of();
                    case "isSet" -> values.containsKey(args[0]);
                    case "get" -> values.get(args[0]);
                    default -> values.getOrDefault(args[0], args[1]);
                });
    }

    @AfterEach
    void stop() {
        publisher.supersede();
        worker.shutdownNow();
        worker.close();
        RustPackServe.close(engineConfig().rustBinary());
        http.close();
        client.close();
    }

    @Test
    void iconSnapshotAndDescriptionInvalidateTheCache() throws Exception {
        sources.put(ZipSource.of("a", zip("input"), 1));
        var baseline = publisher.rebuildAsync(false).get();
        assertTrue(baseline.ok(), baseline.error());
        var icon = dir.resolve("icon.png");
        byte[] first = png(1, 1, 1), second = png(1, 1, 2);
        assertEquals(first.length, second.length);
        Files.write(icon, first);
        var stamp = Files.getLastModifiedTime(icon);
        config = RpsConfig.load(settings(Map.of("merge.pack-icon", "icon.png")), dir, null);
        var built = checkIcon(first);
        assertEquals(built, checkIcon(first));
        Files.write(icon, second);
        Files.setLastModifiedTime(icon, stamp);
        var replaced = checkIcon(second);
        assertNotEquals(built.sha1(), replaced.sha1());
        var copy = Files.copy(icon, dir.resolve("copy.png"));
        config = RpsConfig.load(settings(Map.of("merge.pack-icon", copy.toString())), dir, null);
        var moved = checkIcon(second);
        assertEquals(replaced.sha1(), moved.sha1());
        assertTrue(moved.revision() > replaced.revision());
        config = RpsConfig.load(settings(Map.of("merge.pack-icon", copy.toString(),
                "channels.default.description", "updated")), dir, null);
        assertNotEquals(moved.sha1(), checkIcon(second).sha1());
        config = RpsConfig.load(settings(Map.of("merge.pack-icon", "icon.png",
                "channels.default.pack-icon", "")), dir, null);
        assertEquals(baseline.sha1(), checkIcon(null).sha1());
    }

    private BuildResult checkIcon(byte[] expected) throws Exception {
        var result = publisher.rebuildAsync(false).get();
        assertTrue(result.ok(), result.error());
        try (var archive = new ZipFile(config.outputDir().resolve("merged.zip").toFile())) {
            var entry = archive.getEntry("pack.png");
            if (expected == null) assertNull(entry);
            else assertArrayEquals(expected, archive.getInputStream(entry).readAllBytes());
        }
        return result;
    }

    private static byte[] png(int width, int height, int color) throws IOException {
        var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        image.setRGB(0, 0, color);
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    @Test
    void lostOrReplacedStagingIconIsRetriedForIdenticalInputs() throws Exception {
        var source = zip("unchanged");
        byte[] fallback = png(16, 16, 3);
        try (var archive = java.nio.file.FileSystems.newFileSystem(source)) {
            Files.write(archive.getPath("pack.png"), fallback);
        }
        byte[] original = png(16, 16, 1);
        byte[] replacement = png(16, 16, 2);
        Files.write(dir.resolve("icon.png"), original);
        config = RpsConfig.load(settings(Map.of("merge.pack-icon", "icon.png")), dir, null);
        // 取来源快照时，图标已暂存但尚未传给合并器。
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        sources.put(new PackSource() {
            public String id() { return "source"; }
            public int priority() { return 1; }
            public Path file() {
                try (var paths = Files.newDirectoryStream(dir, "rps-icon-*.tmp")) {
                    var staged = paths.iterator().next();
                    assertArrayEquals(original, Files.readAllBytes(staged));
                    switch (attempts.getAndIncrement()) {
                        case 0 -> Files.delete(staged);
                        case 1 -> Files.write(staged, replacement);
                    }
                    return source;
                } catch (IOException error) {
                    throw new AssertionError(error);
                }
            }
        });
        var missing = checkIcon(fallback);
        var changed = checkIcon(fallback);
        assertTrue(changed.revision() > missing.revision());
        var recovered = checkIcon(original);
        assertNotEquals(missing.sha1(), recovered.sha1());
        assertEquals(recovered, checkIcon(original));
    }

    @Test
    void unsafeAndInvalidIconsWarnWithoutBlockingPublication() throws Exception {
        sources.put(ZipSource.of("a", zip("input"), 1));
        var root = Files.createDirectory(dir.resolve("server"));
        var outside = Files.write(dir.resolve("outside.png"), png(1, 1, 3));
        var link = root.resolve("link");
        var target = Files.createDirectory(dir.resolve("external"));
        Files.copy(outside, target.resolve("icon.png"));
        linkDirectory(link, target);
        assertTrue(Files.isSameFile(target.resolve("icon.png"), link.resolve("icon.png")));
        config = RpsConfig.load(settings(Map.of("merge.pack-icon", "server/link/icon.png")), dir, null);
        checkIcon(null); // 链接目标仍在根目录内也应拒绝。
        Files.createFile(root.resolve("empty"));
        Files.writeString(root.resolve("text"), "fake");
        Files.write(root.resolve("truncated"), java.util.Arrays.copyOf(png(1, 1, 1), 33));
        Files.write(root.resolve("large"), new byte[1_048_577]);
        Files.write(root.resolve("wide"), png(64, 32, 1));
        Files.write(root.resolve("oversized"), png(513, 513, 1));
        var warnings = new ArrayList<String>();
        log.setFilter(record -> {
            if (record.getLevel() == java.util.logging.Level.WARNING) warnings.add(record.getMessage());
            return true;
        });
        for (String name : List.of("missing", "../outside.png", outside.toString(), "link/icon.png",
                ".", "bad\0path", "empty", "text", "truncated", "large", "wide", "oversized")) {
            warnings.clear();
            config = RpsConfig.load(settings(Map.of("merge.pack-icon", name,
                    "output.dir", dir.resolve("merged").toString())), root, null);
            checkIcon(null);
            assertTrue(warnings.stream().anyMatch(w -> w.contains("pack-icon") && w.contains(name)), name + warnings);
        }
        byte[] valid = png(512, 512, 1);
        Files.write(root.resolve("oversized"), valid);
        checkIcon(valid);
        Files.delete(root.resolve("oversized"));
        checkIcon(null);
    }

    @Test
    void publishedBeforeCompletionAndImmediatelyWithdrawnOnEmpty() throws Exception {
        assertFalse(config.serveBeforeReady());
        assertUnavailable(503, baseUrl());
        Path file = zip("alpha");
        String actual = Hashing.sha1Hex(file);
        PackSource declared = new ZipSource("a", true, file, actual.toUpperCase(), 1, List.of());
        CountDownLatch start = new CountDownLatch(1);
        worker.submit(() -> { start.await(); return null; });
        var future = service.batchAndRebuildAsync(List.of(declared), Set.of(), false)
                .thenApply(result -> {
                    assertTrue(result.ok(), result.error());
                    assertEquals(result.url(), http.lastUrl());
                    assertEquals(result.url(), resolve(UUID.randomUUID(), result.sha1()).url());
                    var response = get(result.url());
                    assertEquals(200, response.statusCode());
                    assertEquals(result.sha1(), Hashing.sha1Hex(response.body()));
                    assertEquals(result.bytes(), response.body().length);
                    assertEquals("public, max-age=31536000, immutable",
                            response.headers().firstValue("Cache-Control").orElseThrow());
                    return result;
                });
        start.countDown();
        BuildResult first = future.get(10, TimeUnit.SECONDS);
        assertFalse(first.empty());
        assertEquals(Map.of("a", actual), first.includedSources());
        assertThrows(UnsupportedOperationException.class, () -> first.includedSources().clear());
        assertEquals("default", first.channel());
        assertEquals(UUID.nameUUIDFromBytes("rps:channel:default".getBytes(StandardCharsets.UTF_8)), first.packUuid());
        assertTrue(first.url().endsWith("/packs/default/" + first.sha1() + ".zip"));
        assertEquals(200, get(baseUrl()).statusCode());
        assertEquals(0, notices);

        var bad = new ZipSource("a", true, file, "0".repeat(40), 1, List.of());
        BuildResult failure = service.batchAndRebuildAsync(List.of(bad), Set.of(), true).get();
        assertFalse(failure.ok());
        assertTrue(failure.error().contains("SHA-1"));
        assertEquals(first.revision(), failure.revision());
        assertEquals(first.includedSources(), failure.includedSources());
        assertEquals(200, get(first.url()).statusCode());

        BuildResult empty = service.batchAndRebuildAsync(List.of(), Set.of("a"), false).get();
        assertTrue(empty.ok(), empty.error());
        assertTrue(empty.empty());
        assertEquals("", empty.sha1());
        assertEquals("", empty.url());
        assertEquals(0, empty.bytes());
        assertEquals(0, empty.entryCount());
        assertEquals(Map.of(), empty.includedSources());
        assertTrue(empty.revision() > first.revision());
        assertEquals(first.packUuid(), removed);
        assertUnavailable(404, first.url());
        assertUnavailable(404, baseUrl());
        assertFalse(Files.exists(config.outputDir().resolve("merged.zip")));
    }

    private static void linkDirectory(Path link, Path target) throws Exception {
        if (System.getProperty("os.name").startsWith("Windows")) {
            var builder = new ProcessBuilder("pwsh", "-NoProfile", "-Command",
                    "New-Item -ItemType Junction -Path $env:LINK_DIR -Target $env:REAL_DIR -ErrorAction Stop");
            builder.environment().put("LINK_DIR", link.toString());
            builder.environment().put("REAL_DIR", target.toString());
            var process = builder.redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), output);
        } else {
            Files.createSymbolicLink(link, target);
        }
        assertTrue(Files.isSameFile(link, target));
    }

    @Test
    void stagingCleanupNeverTraversesLinkedDirectories(@TempDir Path outside) throws Exception {
        Path staging = Files.createDirectory(outside.resolve(".rps-staging"));
        var sentinels = List.of(outside.resolve("rps-icon-123.tmp"),
                outside.resolve("rps-icon-" + UUID.randomUUID() + ".tmp"),
                staging.resolve("rps-icon-123.tmp"), staging.resolve("rps-source-1.staging.zip"));
        for (Path sentinel : sentinels) Files.writeString(sentinel, "preserve");
        Path channel = new PackChannel("a").directory(config.outputDir());
        Files.createDirectories(channel.getParent());
        linkDirectory(channel, outside);
        linkDirectory(dir.resolve("channels"), outside);
        linkDirectory(config.outputDir().resolve(".rps-staging"), staging);
        Files.createDirectories(outside.resolve("a/.rps-staging"));
        Path nested = Files.writeString(outside.resolve("a/.rps-staging/rps-icon-123.tmp"), "preserve");
        PublicationStaging.INSTANCE.clean(dir, channel);
        for (Path sentinel : sentinels) assertEquals("preserve", Files.readString(sentinel));
        PublicationStaging.INSTANCE.clean(dir, dir.resolve("channels/a"));
        assertEquals("preserve", Files.readString(nested));
        PublicationStaging.INSTANCE.clean(dir, config.outputDir());
        for (Path sentinel : sentinels) assertEquals("preserve", Files.readString(sentinel));
    }

    @Test
    void sharedDataFolderPreservesRegisteredIconNames() throws Exception {
        http.close();
        config = RpsConfig.load(settings(Map.of("output.dir", ".")), dir, null);
        startHttp();
        assertEquals(dir, config.outputDir());
        Path input = dir.resolve("rps-icon-" + UUID.randomUUID() + ".tmp");
        byte[] bytes = Files.readAllBytes(zip("registered"));
        Files.write(input, bytes);
        sources.put(ZipSource.of("input", input, 1));
        BuildResult result = publisher.rebuildAsync(false).get();
        assertTrue(result.ok(), result.error());
        assertArrayEquals(bytes, Files.readAllBytes(input));
    }

    @Test
    void onlyOwnedStagingFilesAreSweptEvenWhenSharedFilesAreInputs() throws Exception {
        var protectedFiles = new java.util.HashMap<Path, byte[]>();
        var leftovers = new java.util.ArrayList<Path>();
        Path linked = dir.resolve("rps-icon-" + UUID.randomUUID() + ".tmp");
        Path target = Files.createDirectory(dir.resolve("user"));
        linkDirectory(linked, target);
        leftovers.add(Files.createFile(dir.resolve("rps-icon-" + UUID.randomUUID() + ".tmp")));
        for (Path root : List.of(dir, config.outputDir())) {
            Path staging = Files.createDirectories(root.resolve(".rps-staging"));
            leftovers.add(Files.createFile(staging.resolve("rps-icon-" + UUID.randomUUID() + ".tmp")));
            leftovers.add(Files.createFile(staging.resolve("rps-icon-123.tmp")));
            for (String name : List.of("rps-merged-1.staging.zip", ".rps-merged-1.staging.zip.123.tmp",
                    "rps-source-13.staging.zip", "rps-alias-14.staging.zip", "rps-state-4.tmp", "rps-conflicts-3.tmp")) {
                leftovers.add(Files.createFile(staging.resolve(name)));
            }
            for (String name : List.of("source.tmp", "alias.tmp", "user.tmp", "merged.zip.tmp", "state.json.tmp",
                    "merged-12.staging.zip", "rps-source-22.staging.zip", ".rps-staging/user.tmp",
                    "rps-icon-123.tmp", "rps-icon-custom.tmp", ".rps-staging/rps-icon-bad-uuid.tmp",
                    "rps-icon-AAAAAAAA-AAAA-AAAA-AAAA-AAAAAAAAAAAA.tmp")) {
                Path path = root.resolve(name);
                byte[] bytes = Files.readAllBytes(zip("preserve"));
                Files.write(path, bytes);
                protectedFiles.put(path, bytes);
            }
        }
        Path uuidInput = config.outputDir().resolve("rps-icon-" + UUID.randomUUID() + ".tmp");
        byte[] bytes = Files.readAllBytes(zip("registered"));
        Files.write(uuidInput, bytes);
        protectedFiles.put(uuidInput, bytes);
        sources.put(ZipSource.of("input", config.outputDir().resolve("source.tmp"), 1));
        sources.put(ZipSource.of("numeric", config.outputDir().resolve("rps-icon-123.tmp"), 2));
        sources.put(ZipSource.of("uuid", uuidInput, 3));
        BuildResult result = publisher.rebuildAsync(false).get();
        assertTrue(result.ok(), result.error());
        assertTrue(Files.isSameFile(linked, target));
        for (Path path : leftovers) assertFalse(Files.exists(path), path.toString());
        for (var file : protectedFiles.entrySet()) assertArrayEquals(file.getValue(), Files.readAllBytes(file.getKey()));
    }

    @Test
    void blankFailureNeverBecomesThePreviousSuccessForConcurrentWaiters() throws Exception {
        sources.put(ZipSource.of("a", zip("first"), 1));
        BuildResult first = publisher.rebuildAsync(false).get();
        assertTrue(first.ok());
        zip("other");
        for (String message : new String[]{"", "   ", null}) {
            CountDownLatch start = new CountDownLatch(1);
            worker.submit(() -> { start.await(); return null; });
            publishError = new IllegalStateException(message);
            var batch = IntStream.range(0, 32).mapToObj(i -> publisher.rebuildAsync(true)).toList();
            start.countDown();
            for (var waiter : batch) {
                BuildResult failure = waiter.get(5, TimeUnit.SECONDS);
                assertFalse(failure.ok());
                assertFalse(failure.error().isBlank());
                assertEquals(first.revision(), failure.revision());
                assertEquals(first.sha1(), failure.sha1());
            }
            assertFalse(publisher.buildResult().ok());
            assertEquals(first.sha1(), http.sha1());
            assertEquals(first.sha1(), Hashing.sha1Hex(config.outputDir().resolve("merged.zip")));
        }
        assertTrue(publisher.rebuildAsync(true).get().ok());
        assertEquals(1, notices);
    }

    @Test
    void deliveryFailureDoesNotAdvancePersistedGenerationAndRetryAfterRestartAnnounces() throws Exception {
        sources.put(ZipSource.of("a", zip("first"), 1));
        BuildResult first = publisher.rebuildAsync(false).get();
        byte[] prior = Files.readAllBytes(dir.resolve("state.json"));
        zip("next");
        publishError = new IllegalStateException("delivery unavailable");
        var failure = publisher.rebuildAsync(true).get();
        assertFalse(failure.ok());
        assertEquals(first.sha1(), state.lastSha1());
        assertEquals(first.version(), state.generation());
        assertArrayEquals(prior, Files.readAllBytes(dir.resolve("state.json")));
        assertEquals(0, notices);
        publisher.supersede();
        state = new StateStore(dir.resolve("state.json"));
        assertEquals(first.revision(), state.revision());
        var restarted = new PackPublisher(this);
        var retry = restarted.rebuildAsync(true).get();
        assertTrue(retry.ok(), retry.error());
        assertEquals(first.version() + 1, retry.version());
        assertEquals(first.revision() + 1, retry.revision());
        assertEquals(retry.sha1(), http.sha1());
        assertEquals(1, notices);
        restarted.supersede();
    }

    @Test
    void firstDeliveryFailureKeepsHttpClosedAndCachedBuildRetriesRetiredCleanup() throws Exception {
        sources.put(ZipSource.of("a", zip("first"), 1));
        publishError = new IllegalStateException("offline");
        assertFalse(publisher.rebuildAsync(true).get().ok());
        assertUnavailable(503, baseUrl());
        var success = publisher.rebuildAsync(true).get();
        assertTrue(success.ok());
        Path retired = PackChannel.DEFAULT.file(config.outputDir(), "0".repeat(40));
        Files.createFile(retired);
        assertEquals(success, publisher.rebuildAsync(false).get());
        assertFalse(Files.exists(retired));
        assertEquals(200, get(success.url()).statusCode());
    }

    @Test
    void aliasFailureCannotCommitAndSuppressRetry() throws Exception {
        sources.put(ZipSource.of("a", zip("input"), 1));
        Path alias = config.outputDir().resolve("merged.zip");
        Files.delete(alias);
        Files.createDirectory(alias);
        assertFalse(publisher.rebuildAsync(true).get().ok());
        assertEquals(0L, state.revision());
        assertFalse(Files.exists(dir.resolve("state.json")));
        assertUnavailable(503, baseUrl());
        Files.delete(alias);
        assertTrue(publisher.rebuildAsync(true).get().ok());
        assertEquals(1, notices);
    }

    @Test
    void failedCommitNeverExposesPendingDigestOrInvalidatesInFlightReceipts() throws Exception {
        sources.put(ZipSource.of("a", zip("first"), 1));
        BuildResult first = publisher.rebuildAsync(false).get();
        zip("other");
        Path blocked = dir.resolve(".rps-staging");
        Files.delete(blocked);
        Files.createFile(blocked);
        var original = publication.current();
        var receipts = new PackReceipts();
        UUID player = UUID.randomUUID();
        var route = new PackReceipts.Route(() -> true, () -> fail(), task -> fail(), () -> fail());
        receipts.send(player, this, original, first.sha1(), route, () -> {});
        UUID rejected = UUID.randomUUID();
        receipts.send(rejected, this, original, first.sha1(), route, () -> {});
        var delayed = receipts.receive(rejected, this, original, PackStatus.DECLINED);
        assertNotNull(delayed);
        preparedUrl = null;
        commitWindow = new CountDownLatch(1);
        CompletableFuture<BuildResult> pending;
        synchronized (state) {
            pending = publisher.rebuildAsync(true);
            assertTrue(commitWindow.await(5, TimeUnit.SECONDS));
            assertNotEquals(first.url(), preparedUrl);
            assertNotEquals(first.sha1(), Hashing.sha1Hex(config.outputDir().resolve("merged.zip")));
            try (var readers = Executors.newFixedThreadPool(4)) {
                var checks = IntStream.range(0, 4).mapToObj(i -> readers.submit(() -> {
                    for (int n = 0; n < 8; n++) {
                        assertEquals(first.sha1(), Hashing.sha1Hex(get(baseUrl()).body()));
                        assertUnavailable(404, preparedUrl);
                        assertSame(original, publication.current());
                    }
                })).toList();
                for (var check : checks) check.get(10, TimeUnit.SECONDS);
            }
            assertFalse(pending.isDone());
        }
        var failed = pending.get(5, TimeUnit.SECONDS);
        assertFalse(failed.ok());
        assertTrue(failed.error().contains("写入发布状态失败"));
        assertSame(original, publication.current());
        assertTrue(receipts.current(rejected, this, publication.current(), delayed));
        var attempt = receipts.receive(player, this, publication.current(), PackStatus.LOADED);
        assertEquals(first.sha1(), attempt.sha1());
        assertTrue(receipts.current(player, this, publication.current(), attempt));
        assertUnavailable(404, preparedUrl);
        assertEquals(first.sha1(), Hashing.sha1Hex(get(first.url()).body()));
        assertEquals(first.sha1(), Hashing.sha1Hex(config.outputDir().resolve("merged.zip")));
        assertEquals(first.revision(), new StateStore(dir.resolve("state.json")).revision());
        Files.delete(blocked);
        assertTrue(publisher.rebuildAsync(true).get().ok());
        assertFalse(receipts.current(rejected, this, publication.current(), delayed));
        assertEquals(1, notices);
    }

    @Test
    void inlineCallbacksCanJoinNextRoundThrowOrBlockWithoutStallingOtherWaiters() throws Exception {
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch unblock = new CountDownLatch(1);
        worker.submit(() -> { start.await(); return null; });
        var blocking = publisher.rebuildAsync(false).thenRun(() -> {
            try {
                assertTrue(unblock.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException error) {
                throw new AssertionError(error);
            }
        });
        var nested = publisher.rebuildAsync(false).thenApply(result -> publisher.rebuildAsync(false).join());
        var throwing = publisher.rebuildAsync(false).thenRun(() -> { throw new IllegalStateException("callback"); });
        var other = publisher.rebuildAsync(false);
        start.countDown();
        try {
            assertTrue(other.get(5, TimeUnit.SECONDS).ok());
            assertTrue(nested.get(5, TimeUnit.SECONDS).ok());
            assertThrows(java.util.concurrent.ExecutionException.class, throwing::get);
            worker.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertFalse(publisher.building());
        } finally {
            unblock.countDown();
        }
        blocking.get();
    }

    @Test
    void emptyBatchReadsSnapshotUnlessForcedToRebuildAndAnnounce() throws Exception {
        sources.put(ZipSource.of("a", zip("first"), 1));
        var first = publisher.rebuildAsync(false).get();
        zip("second");
        var cached = service.batchAndRebuildAsync(List.of(), Set.of(), false);
        assertTrue(cached.isDone());
        assertEquals(first, cached.join());
        var next = service.batchAndRebuildAsync(List.of(), Set.of(), true).get();
        assertTrue(next.ok());
        assertEquals(first.revision() + 1, next.revision());
        assertEquals(1, notices);
    }

    @Test
    void pendingJoinFollowsUuidAndLatestPublicationUntilThePlayerCallback() throws Exception {
        var sent = new ArrayList<String>();
        var callbacks = new ArrayList<Runnable>();
        var values = new java.util.HashMap<String, Object>();
        values.put("channels", Map.of("a", Map.of(), "b", Map.of(), "late", Map.of()));
        for (var id : List.of("a", "b", "late")) values.put("channels." + id, Map.of());
        values.put("watch.enabled", false);
        values.put("delivery.http.enabled", false);
        values.put("delivery.http.public-url", baseUrl());
        values.put("delivery.fanout.jitter-ms", 0);
        values.put("delivery.fanout.max-concurrent", 1);
        values.put("channels.default.push-mode", "force");
        values.put("reconcile.managed-channels", List.of("a", "b", "late"));
        try (var manager = new ChannelManager(this)) {
            Runnable reload = () -> manager.reload(RpsConfig.loadChannels(settings(values), dir, null), engineConfig(),
                    (runtime, server) -> new ChannelDelivery() {
                        final Publication publication = new Publication();
                        public PackTarget current() { return publication.current(); }
                        public String baseUrl() { return PackPublisherTest.this.baseUrl(); }
                        public Runnable prepare(String url, String sha) { return publication.prepare(null, url, sha); }
                        public PackTarget resolve(UUID player, String sha) { return current(); }
                        public int pushNow(UUID player, PackTarget current, PackTarget target) {
                            assertSame(current(), current);
                            assertEquals(online, player);
                            sent.add(runtime.getChannel().id() + ":" + target.sha1());
                            return 1;
                        }
                        public int push(UUID player, boolean force) {
                            sent.add(runtime.getChannel().id() + ":" + force);
                            return 1;
                        }
                        public PackStatus status(UUID player) { return PackStatus.UNKNOWN; }
                        public void setWatermark(moe.nekomc.resourcepack.delivery.WatermarkService service) {}
                        public void close() {}
                    }, uuid -> fail());
            reload.run();
            var source = ZipSource.of("layer", zip("first"), 1);
            var service = manager.service();
            for (var id : List.of("default", "a", "b")) {
                assertTrue(service.channel(id).batchAndRebuildAsync(List.of(source), Set.of(), false).get().ok());
            }
            var left = UUID.randomUUID();
            manager.join(left, uuid -> fail(), callbacks::add);
            manager.quit(left);
            manager.join(online, uuid -> fail(), callbacks::add);
            assertEquals(1, timers.size());
            timers.getFirst().run();
            assertEquals(1, callbacks.size());
            manager.quit(online);
            var popped = new ArrayList<UUID>();
            manager.join(online, popped::add, callbacks::add);
            callbacks.removeFirst().run();
            assertTrue(sent.isEmpty());
            timers.getFirst().run();
            timers.getFirst().run();
            assertEquals(1, callbacks.size());
            var primary = manager.primary().getPublisher();
            primary.fanout().enqueue(List.of(UUID.randomUUID()), primary.snapshot().sha1(), false);
            timers.getLast().run();
            assertTrue(sent.isEmpty());
            assertEquals(2, primary.fanout().stats().getQueued());

            values.put("channels.a.prompt", "changed");
            var old = manager.all().stream().filter(r -> r.getChannel().id().equals("a")).findFirst().orElseThrow();
            reload.run();
            assertFalse(old.getPublisher().isActive());
            var a = service.channel("a").rebuildAsync(false).get();
            assertTrue(a.ok(), a.error());
            assertTrue(service.channel("b").batchAndRebuildAsync(List.of(), Set.of("layer"), false).get().empty());
            zip("second");
            var latest = service.rebuildAsync(true).get();
            assertTrue(latest.ok(), latest.error());
            assertEquals(1, timers.size());
            callbacks.removeFirst().run();
            assertEquals(Set.of(service.channel("b").packUuid(), service.channel("late").packUuid()), Set.copyOf(popped));
            assertEquals(List.of("default:" + latest.sha1(), "a:" + a.sha1()), sent);
            assertTrue(service.channel("late").batchAndRebuildAsync(List.of(source), Set.of(), false).get().ok());
            timers.forEach(Runnable::run);
            assertEquals("late:false", sent.getLast());
            zip("third");
            assertTrue(service.rebuildAsync(true).get().ok());
            timers.forEach(Runnable::run);
            assertEquals("default:true", sent.getLast());
            assertEquals(4, sent.size());
            manager.quit(online);
            for (var runtime : manager.all()) {
                var controller = runtime.getPublisher().fanoutOrNull();
                if (controller == null) continue;
                assertEquals(0, controller.stats().getQueued());
                assertEquals(0, controller.stats().getInflight());
            }
        }
        assertTrue(timers.isEmpty());
    }

    @Test
    void pushCommandStopsBeforeFanoutForEmptyPublication() throws Exception {
        assertTrue(publisher.rebuildAsync(false).get().empty());
        var host = (CommandHost) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{CommandHost.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "delivery" -> this;
                    case "publisher" -> publisher;
            case "reload" -> throw new IllegalArgumentException("delivery.http.public-url 必须是有效的 HTTP(S) 绝对地址");
                    default -> throw new AssertionError(method.getName());
                });
        var replies = new java.util.ArrayList<String>();
        CommandSenderRef console = new CommandSenderRef() {
            public String getName() { return "console"; }
            public UUID getPlayerId() { return null; }
            public boolean hasPermission(String node) { return true; }
            public void sendMessage(String message) { replies.add(message); }
        };
        assertTrue(new RpsCommand(host).execute(console, List.of("push")));
        assertTrue(replies.getFirst().contains("没有可推送"));
        assertNull(publisher.fanoutOrNull());
        assertTrue(new RpsCommand(host).execute(console, List.of("reload")));
        assertTrue(replies.getLast().contains("delivery.http.public-url"));
    }

    @Test
    void failedStateWriteCannotReopenWithdrawnAssetsAndRetryRecovers() throws Exception {
        sources.put(ZipSource.of("a", zip("data"), 1));
        BuildResult first = publisher.rebuildAsync(false).get();
        assertTrue(first.ok());
        sources.clear();
        Path blocked = dir.resolve(".rps-staging");
        Files.delete(blocked);
        Files.createFile(blocked);
        BuildResult failed = publisher.rebuildAsync(false).get();
        assertFalse(failed.ok());
        assertTrue(failed.error().contains("写入发布状态失败"));
        assertEquals(first.revision(), failed.revision());
        assertEquals("", failed.url());
        assertUnavailable(404, first.url());
        assertUnavailable(404, baseUrl());
        assertEquals(first.packUuid(), removed);
        Files.delete(blocked);
        BuildResult retry = publisher.rebuildAsync(false).get();
        assertTrue(retry.ok() && retry.empty());
        assertTrue(retry.revision() > first.revision());
    }

    @Test
    void automaticHashesAndCacheFollowBytesEvenWithSameSizeAndTime() throws Exception {
        Path file = zip("first");
        var mtime = Files.getLastModifiedTime(file);
        long size = Files.size(file);
        sources.put(ZipSource.of("a", file, 1));
        BuildResult first = publisher.rebuildAsync(false).get();
        assertTrue(first.ok(), first.error());
        assertEquals(Hashing.sha1Hex(file), first.includedSources().get("a"));
        assertEquals(first, publisher.rebuildAsync(true).get());
        assertEquals(0, notices);
        zip("other");
        Files.setLastModifiedTime(file, mtime);
        assertEquals(size, Files.size(file));
        sources.put(new ZipSource("a", true, file, "  ", 1, List.of()));
        BuildResult next = publisher.rebuildAsync(true).get();
        assertTrue(next.ok(), next.error());
        assertEquals(1, notices);
        assertEquals(Hashing.sha1Hex(file), next.includedSources().get("a"));
        assertNotEquals(first.sha1(), next.sha1());
        assertUnavailable(404, first.url());
        assertEquals(next.sha1(), Hashing.sha1Hex(get(next.url()).body()));
        sources.put(new ZipSource("a", true, file, "", 1, List.of()));
        assertEquals(next, publisher.rebuildAsync(false).get());
    }

    @Test
    void concurrentAndReentrantWaitersFollowTheirOwnRound() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pauseSource(entered, release);
        var first = publisher.rebuildAsync(false);
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        sources.put(ZipSource.of("late", zip("later"), 1));
        var next = publisher.rebuildAsync(true);
        var reentrant = first.thenCompose(result -> publisher.rebuildAsync(true));
        assertFalse(next.isDone());
        release.countDown();
        assertTrue(first.get().empty());
        assertTrue(next.get().includedSources().containsKey("late"));
        assertEquals(next.get(), reentrant.get());
        assertEquals(1, notices);

        try (var callers = Executors.newFixedThreadPool(12)) {
            var requests = IntStream.range(0, 1200).mapToObj(i ->
                    CompletableFuture.supplyAsync(() -> publisher.rebuildAsync(false), callers)
                            .thenCompose(future -> future)).toList();
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
            for (var request : requests) assertEquals(next.get(), request.join());
        }
    }

    @Test
    void supersedingInFlightAndQueuedRequestsDoesNotPublish() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        pauseSource(entered, release);
        var first = publisher.rebuildAsync(false);
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        var queued = publisher.rebuildAsync(true);
        publisher.supersede();
        assertFalse(first.get(1, TimeUnit.SECONDS).ok());
        assertFalse(queued.get(1, TimeUnit.SECONDS).ok());
        release.countDown();
        worker.submit(() -> {}).get();
        assertUnavailable(503, baseUrl());
        assertEquals(0L, state.revision());
    }

    @Test
    void shutdownAndRejectedSchedulingSettleWaiters() throws Exception {
        worker.shutdown();
        assertFalse(publisher.rebuildAsync(true).get().ok());
        assertFalse(publisher.building());
        publisher.supersede();
        assertFalse(publisher.rebuildAsync(false).get().ok());
    }

    @Test
    void legacyReflectionAndDynamicProxyStillWork() throws Exception {
        Class<?> api = Class.forName("moe.nekomc.resourcepack.api.ResourcePackService");
        Class<?> source = Class.forName("moe.nekomc.resourcepack.api.PackSource");
        Object proxy = Proxy.newProxyInstance(source.getClassLoader(), new Class<?>[]{source},
                (instance, method, args) -> switch (method.getName()) {
                    case "id" -> "legacy";
                    case "file" -> dir.resolve("legacy.zip");
                    case "priority" -> 1;
                    default -> java.lang.reflect.InvocationHandler.invokeDefault(instance, method, args);
                });
        Files.copy(zip("proxy"), dir.resolve("legacy.zip"));
        assertEquals(boolean.class, api.getMethod("register", source).getReturnType());
        assertEquals(void.class, api.getMethod("rebuild", boolean.class).getReturnType());
        assertEquals(CompletableFuture.class, api.getMethod("rebuildAsync", boolean.class).getReturnType());
        assertEquals(int.class, api.getMethod("version").getReturnType());
        assertEquals(int.class, api.getMethod("push", UUID.class, boolean.class).getReturnType());
        assertTrue(ResourcePackService.class.isInstance(service));
        assertEquals(true, api.getMethod("register", source).invoke(service, proxy));
        var future = (CompletableFuture<?>) api.getMethod("rebuildAsync", boolean.class).invoke(service, false);
        assertTrue(((BuildResult) future.get()).includedSources().containsKey("legacy"));
        assertEquals(true, api.getMethod("unregister", String.class).invoke(service, "legacy"));
        assertTrue(service.rebuildAsync(false).get().empty());
        var legacy = BuildResult.class.getConstructor(boolean.class, String.class, long.class, String.class,
                int.class, long.class, String.class).newInstance(true, "abc", 3L, "url", 2, 1L, null);
        assertEquals(3L, legacy.version());
        assertEquals("abc", legacy.sha1());
    }

    private void pauseSource(CountDownLatch entered, CountDownLatch release) {
        sources.put(new PackSource() {
            public String id() { return "disabled"; }
            public Path file() { return dir; }
            public int priority() { return 0; }
            public boolean enabled() {
                entered.countDown();
                try {
                    return !release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException error) {
                    throw new AssertionError(error);
                }
            }
        });
    }

    private Path zip(String text) throws IOException {
        Path file = dir.resolve("source.zip");
        try (var out = new ZipOutputStream(Files.newOutputStream(file))) {
            out.putNextEntry(new ZipEntry("pack.mcmeta"));
            out.write("{\"pack\":{\"pack_format\":46,\"description\":\"test\"}}".getBytes(StandardCharsets.UTF_8));
            out.putNextEntry(new ZipEntry("assets/demo/file.txt"));
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return file;
    }

    private HttpResponse<byte[]> get(String url) {
        try {
            return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5)).build(),
                    HttpResponse.BodyHandlers.ofByteArray());
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private void assertUnavailable(int status, String url) {
        var response = get(url);
        assertEquals(status, response.statusCode());
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElseThrow());
    }

    public RpsConfig config() { return config; }
    public Logger logger() { return log; }
    public Path dataFolder() { return dir; }
    public StateStore stateStore() {
        if (commitWindow != null && preparedUrl != null) commitWindow.countDown();
        return state;
    }
    public SourceRegistry registry() { return sources; }
    public EngineConfig engineConfig() {
        String binary = System.getenv("RPS_PACK_BIN");
        if (binary == null || binary.isBlank()) {
            String name = System.getProperty("os.name").startsWith("Windows") ? "rps-pack.exe" : "rps-pack";
            binary = Path.of("..", "rust", "rps-pack", "target", "release", name).toString();
        }
        return new EngineConfig(Path.of(binary).toAbsolutePath().normalize(), 10000);
    }
    public Scheduler scheduler() { return this; }
    public Cancellable runAsyncNow(Runnable task) { worker.execute(task); return () -> {}; }
    public Cancellable runAsyncTimer(long delay, long interval, Runnable task) {
        timers.add(task);
        return () -> timers.remove(task);
    }
    public PackDelivery delivery() { return this; }
    public String baseUrl() { return "http://localhost:" + http.port() + http.urlPath(); }
    public Runnable prepare(String url, String sha1) {
        if (publishError != null) {
            var once = publishError;
            publishError = null;
            throw once;
        }
        preparedUrl = url;
        return publication.prepare(http, url, sha1);
    }
    public BuildResult snapshot() { return publisher.buildResult(); }
    public void remove(UUID packUuid) { removed = packUuid; }
    public void rebuild(boolean announce) { publisher.rebuild(announce); }
    public CompletableFuture<BuildResult> rebuildAsync(boolean announce) { return publisher.rebuildAsync(announce); }
    public HostStatus status() { return HostStatus.empty(); }
    public int push(UUID player, boolean force) { throw new AssertionError(); }
    public List<PlayerRef> onlinePlayers() {
        return List.of(new PlayerRef() {
            public UUID uniqueId() { return online; }
            public String name() { return "test"; }
            public void sendMessage(String message) { notices++; }
        });
    }
}
