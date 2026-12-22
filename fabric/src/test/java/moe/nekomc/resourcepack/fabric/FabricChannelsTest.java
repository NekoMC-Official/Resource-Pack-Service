package moe.nekomc.resourcepack.fabric;

import static org.junit.jupiter.api.Assertions.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import moe.nekomc.resourcepack.api.BuildResult;
import moe.nekomc.resourcepack.api.PackChannel;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.api.ResourcePackService;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.core.Hashing;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import moe.nekomc.resourcepack.delivery.PackTarget;
import moe.nekomc.resourcepack.merge.RustPackServe;
import moe.nekomc.resourcepack.pack.ChannelRuntime;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(30)
class FabricChannelsTest {
    @TempDir Path dir;
    private FabricPlatform platform;
    private final Path binary = Path.of(System.getenv().getOrDefault("RPS_PACK_BIN",
            Files.exists(Path.of("build/dist/bin/rps-pack.exe")) ? "build/dist/bin/rps-pack.exe" : "build/dist/bin/rps-pack"))
            .toAbsolutePath();
    private static final Path LAYER = Path.of("../rust/rps-pack/tests/fixtures/multilayer/layer-engine-obf.zip").toAbsolutePath();

    @AfterEach
    void stop() {
        if (platform != null) platform.shutdown();
        RustPackServe.close(binary);
    }

    private ResourcePackService load(String yaml) throws Exception {
        return load(yaml, "off");
    }

    private ResourcePackService load(String yaml, String watermark) throws Exception {
        Files.writeString(dir.resolve("config.yml"), """
                delivery:
                  http: {bind: localhost, port: 0}
                  watermark: {mode: '%s', secret: sample}
                merge:
                  rust:
                    binary: '%s'
                  target-format: 97
                  protect-paths: ['assets/*/items/*.json']
                  protected-conflict: error
                community: {enabled: false}
                watch: {enabled: false}
                """.formatted(watermark, binary) + yaml);
        if (platform == null) platform = new FabricPlatform(Logger.getAnonymousLogger(), dir, dir);
        platform.reload();
        return platform.service();
    }

    private ChannelRuntime runtime(String id) {
        return platform.channels().all().stream().filter(r -> id.equals(r.getChannel().id())).findFirst().orElseThrow();
    }

    private BuildResult change(PackChannel channel, boolean add) throws Exception {
        var future = channel.batchAndRebuildAsync(add ? List.of(ZipSource.of("same", LAYER, 1)) : List.of(),
                add ? Set.of() : Set.of("same"), false);
        platform.tick();
        var result = future.get(10, TimeUnit.SECONDS);
        assertTrue(result.ok(), result.error());
        assertEquals(channel.id(), result.channel());
        assertEquals(channel.packUuid(), result.packUuid());
        return result;
    }

    private static void download(BuildResult result, int expected) throws Exception {
        download(result.url(), result.sha1(), expected);
    }

    private static void download(String url, String sha1, int expected) throws Exception {
        try (var client = HttpClient.newHttpClient()) {
            var request = HttpRequest.newBuilder(URI.create(url)).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            assertEquals(expected, response.statusCode());
            if (expected == 200) assertEquals(sha1, Hashing.sha1Hex(response.body()));
        }
    }

    @Test
    void legacySourcesAndServiceRemainDefault() throws Exception {
        var service = load("sources: [{id: legacy, path: resource.zip}]");
        assertEquals(Set.of("default"), service.channelIds());
        assertSame(service, service.channel("default"));
        assertEquals(dir.resolve("resource.zip"), platform.registry().get("legacy").file());
        assertEquals(UUID.nameUUIDFromBytes("rps:channel:default".getBytes(StandardCharsets.UTF_8)), service.packUuid());
    }

    @Test
    void lookupIsExplicitAndImmutable() throws Exception {
        var service = load("channels: {alpha: {}, disabled: {enabled: false}}");
        assertThrows(UnsupportedOperationException.class, () -> service.channelIds().clear());
        assertEquals(Set.of("default", "alpha"), service.channelIds());
        for (String invalid : List.of("../alpha", "A", "", "disabled", "absent")) {
            assertThrows(IllegalArgumentException.class, () -> service.channel(invalid));
        }
        assertThrows(IllegalArgumentException.class, () -> service.channel(null));
        assertEquals(UUID.nameUUIDFromBytes("rps:channel:alpha".getBytes(StandardCharsets.UTF_8)),
                service.channel("alpha").packUuid());
    }

    @Test
    void channelPolicyAndSourcesAreScoped() throws Exception {
        UUID uuid = UUID.randomUUID();
        var service = load("""
                sources: [{id: common, path: common.zip}]
                channels:
                  extra:
                    uuid: %s
                    required: true
                    announce-required: false
                    prompt: extra
                    push-mode: force
                    sources: [{id: layer, path: layer.zip, priority: -100}]
                """.formatted(uuid));
        var config = runtime("extra").config();
        assertEquals(uuid, service.channel("extra").packUuid());
        assertTrue(config.required());
        assertFalse(config.announceRequired());
        assertFalse(platform.config().required());
        assertEquals("extra", config.prompt());
        assertEquals("force", config.pushMode());
        assertEquals(List.of(ZipSource.of("layer", dir.resolve("layer.zip"), -100)), config.sources());
        assertEquals(97, config.getGuards().target());
        assertEquals("error", config.getGuards().conflict());
    }

    @Test
    void malformedChannelPlansAreRejectedBeforeActivation() throws Exception {
        var service = load("channels: {active: {}}");
        var previous = runtime("active");
        for (String invalid : List.of("channels: {default: {enabled: false}}", "channels: {a: {uuid: bad}}",
                "channels: {'../unsafe': {}}", "channels: {a: {sources: [invalid]}}",
                "channels: {a: {enabled: 1}}", "channels: {a: {push-mode: invalid}}",
                "channels: {a: {uuid: '%1$s'}, b: {uuid: '%1$s'}}".formatted(UUID.randomUUID()),
                "channels: {active: {}}\nreconcile: {managed-channels: {active: '" + UUID.randomUUID() + "'}}", "channels: [")) {
            assertThrows(IllegalArgumentException.class, () -> load(invalid), invalid);
            assertSame(previous, runtime("active"));
            assertSame(service, platform.service());
            assertTrue(previous.getPublisher().isActive());
        }
    }

    @Test
    void invalidPublicUrlsAreRejected() {
        for (String url : List.of("file:///pack.zip", "relative", "https://host:0", "http://host:65536", "https://host/#bad")) {
            var source = new FabricConfigSource(Map.of("delivery", Map.of("http", Map.of("public-url", url))));
            assertThrows(IllegalArgumentException.class, () -> RpsConfig.load(source, dir, null), url);
        }
    }

    @Test
    void equalDigestsHaveIndependentRoutesAndWithdrawal() throws Exception {
        var service = load("channels: {a: {}, b: {}}");
        var base = change(service, true);
        var a = change(service.channel("a"), true);
        var b = change(service.channel("b"), true);
        assertEquals(a.sha1(), b.sha1());
        assertTrue(b.url().endsWith("/packs/b/" + b.sha1() + ".zip"));
        download(b, 200);
        var empty = change(service.channel("b"), false);
        assertTrue(empty.empty());
        assertEquals("", empty.url());
        assertTrue(empty.revision() > b.revision());
        assertEquals(a.revision(), service.channel("a").revision());
        assertEquals(Set.of("same"), service.channel("a").sourceIds());
        assertEquals(Set.of(), service.channel("b").sourceIds());
        download(b, 404);
        download(a, 200);
        download(base, 200);
        assertTrue(Files.exists(dir.resolve("channels/b/state.json")));
    }

    @Test
    void joinSubtractsReadyChannelsAndRestoresOnReturn() throws Exception {
        var service = load("""
                channels: {a: {}, b: {}, remote: {enabled: false}}
                reconcile: {managed-channels: [a, b, remote, absent]}
                """);
        change(service.channel("a"), true);
        var empty = service.channel("b").rebuildAsync(false);
        platform.tick();
        assertTrue(empty.get(10, TimeUnit.SECONDS).empty());
        var removed = new ArrayList<UUID>();
        var player = UUID.randomUUID();
        platform.channels().join(player, removed::add);
        var remote = UUID.nameUUIDFromBytes("rps:channel:remote".getBytes(StandardCharsets.UTF_8));
        var absent = UUID.nameUUIDFromBytes("rps:channel:absent".getBytes(StandardCharsets.UTF_8));
        assertEquals(Set.of(service.channel("b").packUuid(), remote, absent), Set.copyOf(removed));
        assertEquals(1, runtime("a").getPublisher().fanout().stats().getQueued());
        assertNull(runtime("b").getPublisher().fanoutOrNull());
        platform.onQuit(player);
        change(service.channel("b"), true);
        removed.clear();
        platform.channels().join(player, removed::add);
        assertEquals(Set.of(remote, absent), Set.copyOf(removed));
        assertEquals(1, runtime("b").getPublisher().fanout().stats().getQueued());
        assertNotSame(runtime("a").getPublisher().fanout(), runtime("b").getPublisher().fanout());
    }

    @Test
    void customManagedUuidDoesNotRequireLocalPack() throws Exception {
        UUID remote = UUID.randomUUID();
        load("reconcile: {managed-channels: {remote: '" + remote + "'}}");
        var removed = new ArrayList<UUID>();
        platform.channels().join(UUID.randomUUID(), removed::add);
        assertEquals(List.of(remote), removed);
    }

    @Test
    void reloadRetiresOnlyRemovedEndpointsAndPreservesHandles() throws Exception {
        var service = load("channels: {a: {}, b: {}}");
        var handle = service.channel("a");
        var a = change(handle, true);
        var b = change(service.channel("b"), true);
        var old = runtime("b");
        var retired = service.channel("b");
        var ids = service.channelIds();
        load("channels: {a: {}, c: {}}");
        assertFalse(old.getPublisher().isActive());
        assertFalse(retired.register(ZipSource.of("stale", LAYER, 0)));
        assertFalse(retired.snapshot().ok());
        assertEquals("", retired.url());
        assertSame(handle, service.channel("a"));
        assertEquals(Set.of("a", "b", "default"), ids);
        assertEquals(Set.of("a", "c", "default"), service.channelIds());
        assertTrue(runtime("c").getPublisher().isActive());
        download(a, 200);
        download(b, 404);
        assertThrows(IllegalArgumentException.class, () -> load("channels: {a: {uuid: invalid}}"));
        download(a, 200);
    }

    @Test
    void joiningBeforeFirstBuildStillQueuesOnlyConnectedPlayers() throws Exception {
        var service = load("channels: {a: {push-mode: none}}\nreconcile: {managed-channels: [a]}");
        UUID left = UUID.randomUUID();
        platform.channels().join(left, ignored -> fail());
        platform.onQuit(left);
        platform.channels().join(UUID.randomUUID(), ignored -> fail());
        change(service.channel("a"), true);
        assertEquals(1, runtime("a").getPublisher().fanout().stats().getQueued());
    }

    @Test
    void changingUuidPreservesRegistrationsButStartsNewReceipts() throws Exception {
        var service = load("channels: {a: {}}");
        var handle = service.channel("a");
        var before = change(handle, true);
        var receipts = runtime("a").getReceipts();
        var nextId = UUID.randomUUID();
        load("channels: {a: {uuid: '" + nextId + "'}}");
        assertSame(handle, service.channel("a"));
        assertEquals(nextId, handle.packUuid());
        assertNotSame(receipts, runtime("a").getReceipts());
        var future = handle.rebuildAsync(false);
        platform.tick();
        var after = future.get(10, TimeUnit.SECONDS);
        assertTrue(after.ok(), after.error());
        assertEquals(before.includedSources(), after.includedSources());
        assertEquals(before.version(), after.version());
        assertTrue(before.revision() < after.revision());
        assertEquals(nextId, after.packUuid());
    }

    @Test
    void sameWatermarkDigestHasIndependentVariantRoutes() throws Exception {
        var service = load("channels: {extra: {}}", "comment");
        var a = change(service, true);
        var b = change(service.channel("extra"), true);
        var id = UUID.randomUUID();
        var first = runtime("default").delivery().resolve(id, a.sha1());
        var second = runtime("extra").delivery().resolve(id, b.sha1());
        assertEquals(first.sha1(), second.sha1());
        assertNotEquals(first.url(), second.url());
        assertTrue(second.url().contains("/pack/v/extra/"));
        download(a, 404);
        download(b, 404);
        download(second.url(), second.sha1(), 200);
        change(service.channel("extra"), false);
        download(second.url(), second.sha1(), 404);
        download(first.url(), first.sha1(), 200);
    }

    @Test
    void receiptsDoNotCrossChannelsOrConnections() throws Exception {
        load("channels: {a: {}, b: {}}");
        var a = runtime("a").getReceipts();
        var b = runtime("b").getReceipts();
        var player = UUID.randomUUID();
        var connection = new Object();
        var target = new PackTarget("url", "digest");
        var route = new PackReceipts.Route(() -> true, () -> fail(), task -> fail(), null);
        a.send(player, connection, target, "one", route, () -> {});
        b.send(player, connection, target, "two", route, () -> {});
        assertNull(b.receive(player, new Object(), target, PackStatus.LOADED));
        assertEquals("one", a.receive(player, connection, target, PackStatus.LOADED).sha1());
        assertEquals("two", b.receive(player, connection, target, PackStatus.DECLINED).sha1());
        platform.onQuit(player);
        assertFalse(b.sent(player, connection, target));
        assertFalse(a.sent(player, connection, target));
    }
}
