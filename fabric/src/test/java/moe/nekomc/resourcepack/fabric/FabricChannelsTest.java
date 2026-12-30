package moe.nekomc.resourcepack.fabric;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import java.awt.image.BufferedImage;
import java.lang.reflect.Proxy;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import moe.nekomc.resourcepack.command.CommandSenderRef;
import moe.nekomc.resourcepack.command.RpsCommand;
import moe.nekomc.resourcepack.api.BuildResult;
import moe.nekomc.resourcepack.api.PackChannel;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.api.ResourcePackService;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.core.Hashing;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.delivery.ChannelDelivery;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import moe.nekomc.resourcepack.delivery.PackTarget;
import moe.nekomc.resourcepack.merge.RustPackServe;
import moe.nekomc.resourcepack.pack.ChannelRuntime;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket.Action;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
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
    void channelAppearanceIsPublishedAndReloaded() throws Exception {
        var image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_RGB);
        for (var name : List.of("global.png", "local.png", "source.png")) {
            image.setRGB(0, 0, name.hashCode());
            ImageIO.write(image, "png", dir.resolve(name).toFile());
        }
        try (var zip = new ZipOutputStream(Files.newOutputStream(dir.resolve("source.zip")))) {
            zip.putNextEntry(new ZipEntry("pack.png"));
            Files.copy(dir.resolve("source.png"), zip);
        }
        String yaml = """
                delivery: {http: {bind: localhost, port: 0}}
                watch: {enabled: false}
                community: {enabled: false}
                merge:
                  rust: {binary: '%s'}
                  pack-format: 46
                  pack-icon: global.png
                  description: global
                channels:
                  a: {sources: [{id: layer, path: source.zip}], pack-icon: local.png, description: custom}
                  b: {sources: [{id: layer, path: source.zip}], pack-icon: '', description: other}
                  c: {sources: [{id: layer, path: source.zip}]}
                """.formatted(binary);
        var config = dir.resolve("config.yml");
        Files.writeString(config, yaml);
        platform = new FabricPlatform(Logger.getAnonymousLogger(), dir, dir);
        platform.reload();
        var before = checkAppearance("a", "local.png", "custom");
        checkAppearance("b", "source.png", "other");
        checkAppearance("c", "global.png", "global");
        Files.writeString(config, yaml.replace("custom", "updated"));
        platform.reload();
        assertNotEquals(before, checkAppearance("a", "local.png", "updated"));
        Files.writeString(config, yaml.replace("local.png", "missing.png"));
        platform.reload();
        checkAppearance("a", "source.png", "custom");
    }

    private String checkAppearance(String id, String icon, String description) throws Exception {
        var future = platform.service().channel(id).rebuildAsync(false);
        platform.tick();
        var result = future.get(10, TimeUnit.SECONDS);
        assertTrue(result.ok(), result.error());
        var path = runtime(id).getChannel().file(platform.config().outputDir(), result.sha1());
        try (var zip = new ZipFile(path.toFile())) {
            assertArrayEquals(Files.readAllBytes(dir.resolve(icon)), zip.getInputStream(zip.getEntry("pack.png")).readAllBytes());
            var meta = zip.getInputStream(zip.getEntry("pack.mcmeta")).readAllBytes();
            assertEquals(description, JsonParser.parseString(new String(meta, StandardCharsets.UTF_8))
                    .getAsJsonObject().getAsJsonObject("pack").get("description").getAsString());
        }
        return result.sha1();
    }

    @Test
    void malformedChannelPlansAreRejectedBeforeActivation() throws Exception {
        var service = load("channels: {active: {}}");
        var previous = runtime("active");
        for (String invalid : List.of("channels: {default: {enabled: false}}", "channels: {a: {uuid: bad}}",
                "channels: {'../unsafe': {}}", "channels: {a: {sources: [invalid]}}",
                "channels: {a: {enabled: 1}}", "channels: {a: {push-mode: invalid}}",
                "channels: {a: {pack-icon: false}}", "channels: {a: {description: [invalid]}}",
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
        var callbacks = new CopyOnWriteArrayList<Runnable>();
        platform.channels().join(player, removed::add, callbacks::add);
        var remote = UUID.nameUUIDFromBytes("rps:channel:remote".getBytes(StandardCharsets.UTF_8));
        var absent = UUID.nameUUIDFromBytes("rps:channel:absent".getBytes(StandardCharsets.UTF_8));
        assertTrue(removed.isEmpty());
        assertEquals(1, runtime("a").getPublisher().fanout().stats().getQueued());
        assertNull(runtime("b").getPublisher().fanoutOrNull());
        awaitBatch(callbacks).run();
        assertEquals(Set.of(service.channel("b").packUuid(), remote, absent), Set.copyOf(removed));
        platform.onQuit(player);
        change(service.channel("b"), true);
        removed.clear();
        platform.channels().join(player, removed::add, callbacks::add);
        assertEquals(1, runtime("b").getPublisher().fanout().stats().getQueued());
        assertNotSame(runtime("a").getPublisher().fanout(), runtime("b").getPublisher().fanout());
        awaitBatch(callbacks).run();
        assertEquals(Set.of(remote, absent), Set.copyOf(removed));
    }

    private Runnable awaitBatch(List<Runnable> callbacks) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (callbacks.isEmpty() && System.nanoTime() < deadline) {
            platform.tick();
            Thread.sleep(5);
        }
        assertEquals(1, callbacks.size());
        return callbacks.removeFirst();
    }

    private PlayerList attachPlayers(List<Runnable> callbacks) throws Exception {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
        var server = mock(MinecraftServer.class);
        var players = mock(PlayerList.class);
        when(server.getPlayerList()).thenReturn(players);
        doAnswer(call -> callbacks.add(call.getArgument(0))).when(server).executeIfPossible(any());
        platform.attach(server);
        for (var channel : platform.service().channelIds()) change(platform.service().channel(channel), true);
        callbacks.clear();
        return players;
    }

    private ServerPlayer online(PlayerList players, UUID id, ServerGamePacketListenerImpl connection) {
        var player = mock(ServerPlayer.class);
        player.connection = connection;
        when(player.getUUID()).thenReturn(id);
        when(player.getGameProfile()).thenReturn(new GameProfile(id, "test"));
        when(players.getPlayer(id)).thenReturn(player);
        when(players.getPlayers()).thenReturn(List.of(player));
        return player;
    }

    @Test
    void threeWatermarkedChannelsSurviveRespawnBeforeDelayAndBeforeBatch() throws Exception {
        var service = load("""
                channels: {a: {required: true}, b: {required: false}}
                reconcile: {managed-channels: [default, a, b, absent]}
                """, "comment");
        var callbacks = new CopyOnWriteArrayList<Runnable>();
        var players = attachPlayers(callbacks);
        var id = UUID.randomUUID();
        var player = online(players, id, mock(ServerGamePacketListenerImpl.class));
        platform.onJoin(player);
        online(players, id, player.connection);
        var batch = awaitBatch(callbacks);
        online(players, id, player.connection);
        verifyNoInteractions(player.connection);
        batch.run();
        var order = inOrder(player.connection);
        order.verify(player.connection).send(any(ClientboundResourcePackPopPacket.class));
        for (var runtime : platform.channels().all()) {
            var delivery = runtime.delivery();
            var variant = delivery.resolve(id, delivery.current().sha1());
            assertNotEquals(delivery.current().sha1(), variant.sha1());
            order.verify(player.connection).send(argThat(packet -> packet instanceof ClientboundResourcePackPushPacket push
                    && push.id().equals(runtime.getChannel().uuid()) && push.url().equals(variant.url())
                    && push.hash().equals(variant.sha1()) && push.required() == runtime.config().announceRequired()));
            assertEquals(PackStatus.PENDING, delivery.status(id));
            assertEquals(1, delivery.watermark().issuedCount());
            download(variant.url(), variant.sha1(), 200);
        }
        assertTrue(callbacks.isEmpty());
        platform.onResponse(player, service.channel("b").packUuid(), Action.SUCCESSFULLY_LOADED);
        platform.onResponse(player, service.channel("a").packUuid(), Action.DECLINED);
        assertEquals(PackStatus.PENDING, runtime("default").delivery().status(id));
        assertEquals(PackStatus.LOADED, runtime("b").delivery().status(id));
        assertEquals(PackStatus.DECLINED, runtime("a").delivery().status(id));
        online(players, id, player.connection);
        platform.tick();
        verify(player.connection).disconnect(any(net.minecraft.network.chat.Component.class));
    }

    @Test
    void reconnectInvalidatesDelayedJoinBatchPushReceiptAndKick() throws Exception {
        var service = load("channels: {default: {required: true}}");
        var callbacks = new CopyOnWriteArrayList<Runnable>();
        var players = attachPlayers(callbacks);
        var id = UUID.randomUUID();
        var first = online(players, id, mock(ServerGamePacketListenerImpl.class));
        platform.onJoin(first);
        var second = online(players, id, mock(ServerGamePacketListenerImpl.class));
        platform.tick();
        assertNull(platform.publisher().fanoutOrNull());
        platform.onJoin(second);
        var batch = awaitBatch(callbacks);
        var delivery = runtime("default").delivery();
        assertEquals(1, delivery.push(id, true));
        var third = online(players, id, mock(ServerGamePacketListenerImpl.class));
        batch.run();
        callbacks.removeFirst().run();
        assertEquals(0, platform.publisher().fanout().stats().getQueued());
        verifyNoInteractions(first.connection, second.connection, third.connection);

        assertEquals(1, delivery.pushNow(id, delivery.current(), delivery.current()));
        platform.onResponse(second, service.packUuid(), Action.DECLINED);
        assertEquals(PackStatus.PENDING, delivery.status(id));
        platform.onResponse(third, service.packUuid(), Action.DECLINED);
        assertEquals(PackStatus.DECLINED, delivery.status(id));
        var fourth = online(players, id, mock(ServerGamePacketListenerImpl.class));
        platform.tick();
        verify(third.connection, never()).disconnect(any(net.minecraft.network.chat.Component.class));
        verifyNoInteractions(fourth.connection);
    }

    @Test
    void queuedReplacementSurvivesRespawnOnSameConnection() throws Exception {
        var service = load("channels: {default: {required: true}}");
        var players = attachPlayers(new CopyOnWriteArrayList<>());
        var id = UUID.randomUUID();
        var connection = mock(ServerGamePacketListenerImpl.class);
        online(players, id, connection);
        var delivery = runtime("default").delivery();
        var target = delivery.current();
        assertEquals(1, delivery.pushNow(id, target, target));
        var update = service.batchAndRebuildAsync(List.of(
                ZipSource.of("same", LAYER.resolveSibling("layer-overlay-base.zip"), 1)), Set.of(), false);
        platform.tick();
        var result = update.get(10, TimeUnit.SECONDS);
        assertTrue(result.ok(), result.error());
        var replacement = delivery.current();
        assertNotEquals(target.sha1(), replacement.sha1());
        assertEquals(1, delivery.pushNow(id, replacement, replacement));
        verify(connection).send(any(ClientboundResourcePackPushPacket.class));
        var respawned = online(players, id, connection);
        platform.onResponse(respawned, service.packUuid(), Action.SUCCESSFULLY_LOADED);
        var order = inOrder(connection);
        order.verify(connection).send(any(ClientboundResourcePackPopPacket.class));
        order.verify(connection).send(argThat(packet -> packet instanceof ClientboundResourcePackPushPacket push
                && push.hash().equals(replacement.sha1()) && push.url().equals(replacement.url())));
        platform.onResponse(respawned, service.packUuid(), Action.SUCCESSFULLY_LOADED);
        assertEquals(replacement.sha1(), delivery.loadedSha1(id));
        for (int tick = 0; tick < PackReceipts.TIMEOUT_TICKS; tick++) platform.tick();
        verify(connection, never()).disconnect(any(net.minecraft.network.chat.Component.class));
    }

    @Test
    void customManagedUuidDoesNotRequireLocalPack() throws Exception {
        UUID remote = UUID.randomUUID();
        load("reconcile: {managed-channels: {remote: '" + remote + "'}}");
        var removed = new ArrayList<UUID>();
        platform.channels().join(UUID.randomUUID(), removed::add, Runnable::run);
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
        var removed = new ArrayList<UUID>();
        platform.channels().join(left, removed::add, Runnable::run);
        platform.onQuit(left);
        platform.channels().join(UUID.randomUUID(), removed::add, Runnable::run);
        var uuid = service.channel("a").packUuid();
        assertEquals(List.of(uuid, uuid), removed);
        change(service.channel("a"), true);
        assertEquals(1, runtime("a").getPublisher().fanout().stats().getQueued());
    }

    @Test
    void managedJoinWithdrawsBeforeFailureAndWaitsForRecovery() throws Exception {
        var channel = load("channels: {a: {push-mode: none}}\nreconcile: {managed-channels: [a]}").channel("a");
        var removed = new ArrayList<UUID>();
        platform.channels().join(UUID.randomUUID(), removed::add, Runnable::run);
        assertEquals(List.of(channel.packUuid()), removed);
        var bad = ZipSource.of("same", LAYER.resolveSibling("layer-bad-mcmeta.zip"), 1);
        var future = channel.batchAndRebuildAsync(List.of(bad), Set.of(), false);
        platform.tick();
        var failed = future.get(10, TimeUnit.SECONDS);
        assertFalse(failed.ok());
        assertTrue(failed.error().contains("pack.mcmeta"), failed.error());
        platform.channels().join(UUID.randomUUID(), removed::add, Runnable::run);
        assertEquals(List.of(channel.packUuid(), channel.packUuid()), removed);
        change(channel, true);
        assertEquals(2, runtime("a").getPublisher().fanout().stats().getQueued());
    }

    @Test
    void correctedSourceOnReloadPushesOnlyToWaitingPlayersStillOnline() throws Exception {
        String config = """
                channels:
                  a:
                    required: true
                    push-mode: none
                    sources: [{id: layer, path: '%s'}]
                reconcile: {managed-channels: [a]}
                """;
        var channel = load(config.formatted(LAYER.resolveSibling("layer-bad-mcmeta.zip"))).channel("a");
        var original = runtime("a").getPublisher();
        var first = channel.rebuildAsync(false);
        platform.tick();
        var failed = first.get(10, TimeUnit.SECONDS);
        assertFalse(failed.ok());
        assertTrue(failed.error().contains("pack.mcmeta"), failed.error());

        var online = UUID.randomUUID();
        var left = UUID.randomUUID();
        var removed = new ArrayList<UUID>();
        platform.channels().join(online, removed::add, Runnable::run);
        platform.channels().join(left, removed::add, Runnable::run);
        assertEquals(List.of(channel.packUuid(), channel.packUuid()), removed);
        platform.channels().quit(left);

        load(config.formatted(LAYER));
        var replacement = runtime("a").getPublisher();
        assertNotSame(original, replacement);
        var retry = channel.rebuildAsync(false);
        platform.tick();
        var ready = retry.get(10, TimeUnit.SECONDS);
        assertTrue(ready.ok(), ready.error());
        var fanout = replacement.fanoutOrNull();
        assertNotNull(fanout);
        assertEquals(1, fanout.stats().getQueued());
        // 同一玩家、同一摘要的重复请求应被去重，验证队列里确实是在线玩家。
        fanout.enqueue(List.of(online), ready.sha1(), true);
        assertEquals(1, fanout.stats().getQueued());
        assertEquals(1, fanout.stats().getDropped());
    }

    @Test
    void reloadBeforeFirstFanoutTickDispatchesOnlyTheRemainingJoinOnce() throws Exception {
        var channel = load("channels: {a: {required: true, push-mode: none}}\nreconcile: {managed-channels: [a]}")
                .channel("a");
        var online = UUID.randomUUID();
        var left = UUID.randomUUID();
        platform.channels().join(online, id -> assertEquals(channel.packUuid(), id), Runnable::run);
        platform.channels().join(left, id -> assertEquals(channel.packUuid(), id), Runnable::run);
        change(channel, true);
        var original = runtime("a").getPublisher();
        assertEquals(2, original.fanoutOrNull().stats().getQueued());
        assertEquals(0, original.fanoutOrNull().stats().getPushed());
        platform.channels().quit(left);

        var pushed = new CopyOnWriteArrayList<UUID>();
        var source = new FabricConfigSource(Map.of(
                "channels", Map.of("a", Map.of("required", true, "push-mode", "none", "prompt", "updated")),
                "reconcile", Map.of("managed-channels", List.of("a")), "watch", Map.of("enabled", false),
                "delivery", Map.of("http", Map.of("port", 0, "bind", "localhost"), "fanout", Map.of("jitter-ms", 0))));
        platform.channels().reload(RpsConfig.loadChannels(source, dir, null), platform.engineConfig(), (runtime, http) -> {
            var delivery = new FabricPackDelivery(platform, runtime, http);
            // 只替换实际发包，保留发布、地址解析和异步调度。
            return (ChannelDelivery) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{ChannelDelivery.class},
                    (proxy, method, args) -> {
                        if (!method.getName().equals("push")) return method.invoke(delivery, args);
                        pushed.add((UUID) args[0]);
                        return 1;
                    });
        }, id -> fail("unexpected withdrawal"));
        var replacement = runtime("a").getPublisher();
        assertNotSame(original, replacement);
        var future = channel.rebuildAsync(false);
        platform.tick();
        var ready = future.get(10, TimeUnit.SECONDS);
        assertTrue(ready.ok(), ready.error());
        var fanout = replacement.fanoutOrNull();
        assertNotNull(fanout);
        assertEquals(1, fanout.stats().getQueued());
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (fanout.stats().getPushed() == 0 && System.nanoTime() < deadline) {
            platform.tick();
            Thread.sleep(5);
        }
        assertEquals(List.of(online), pushed);
        assertEquals(1, fanout.stats().getPushed());
        assertEquals(0, fanout.stats().getQueued());
        assertTrue(fanout.closeAndDrainPendingJoins().isEmpty());
    }

    @Test
    void managedJoinWithdrawsBeforeFirstEmptyBuild() throws Exception {
        var channel = load("channels: {a: {}}\nreconcile: {managed-channels: [a]}").channel("a");
        var removed = new ArrayList<UUID>();
        platform.channels().join(UUID.randomUUID(), removed::add, Runnable::run);
        assertEquals(List.of(channel.packUuid()), removed);
        var future = channel.rebuildAsync(false);
        platform.tick();
        assertTrue(future.get(10, TimeUnit.SECONDS).empty());
        assertNull(runtime("a").getPublisher().fanoutOrNull());
    }

    private void reloadChannels(Map<String, ?> channels, Consumer<UUID> retire) {
        var source = new FabricConfigSource(Map.of("channels", channels, "watch", Map.of("enabled", false),
                "delivery", Map.of("http", Map.of("port", 0, "bind", "localhost"))));
        platform.channels().reload(RpsConfig.loadChannels(source, dir, null), platform.engineConfig(),
                (runtime, http) -> new FabricPackDelivery(platform, runtime, http), retire);
    }

    @Test
    void disabledThenReenabledUuidKeepsUnresolvedTerminals() throws Exception {
        load("channels: {a: {}}");
        var receipts = runtime("a").getReceipts();
        var player = UUID.randomUUID();
        var connection = new Object();
        var old = new PackTarget("old", "a");
        var next = new PackTarget("new", "b");
        var timers = new ArrayList<Runnable>();
        var events = new ArrayList<String>();
        var route = new PackReceipts.Route(() -> true, () -> events.add("pop"), timers::add, null);
        receipts.send(player, connection, old, "a", route, () -> events.add("a"));
        reloadChannels(Map.of(), id -> platform.channels().withdrawRetired(id, player, connection, route));
        assertEquals(List.of("a"), events);
        timers.getFirst().run();
        assertEquals(List.of("a", "pop"), events);
        load("channels: {a: {}}");
        assertSame(receipts, runtime("a").getReceipts());
        receipts.send(player, connection, next, "b", route, () -> events.add("b"));
        assertEquals(List.of("a", "pop", "b"), events);
        assertNull(receipts.receive(player, connection, next, PackStatus.DECLINED));
        assertNull(receipts.receive(player, connection, next, PackStatus.LOADED));
    }

    @Test
    void renameWithdrawsThroughReceiptsAndDoesNotCancelQueuedReplacement() throws Exception {
        var uuid = load("channels: {a: {}}").channel("a").packUuid();
        var receipts = runtime("a").getReceipts();
        var connection = new Object();
        var player = UUID.randomUUID();
        var timers = new ArrayList<Runnable>();
        var events = new ArrayList<String>();
        var route = new PackReceipts.Route(() -> true, () -> events.add("pop"), timers::add, () -> fail("kick"));
        receipts.send(player, connection, new PackTarget("old", "a"), "a", route, () -> events.add("a"));
        reloadChannels(Map.of("b", Map.of("uuid", uuid.toString())), id ->
                platform.channels().withdrawRetired(id, player, connection, route));
        assertEquals(1, timers.size());
        assertEquals(List.of("a"), events);
        assertSame(receipts, runtime("b").getReceipts());
        var next = runtime("b").delivery().current();
        receipts.send(player, connection, next, "b", route, () -> events.add("b"));
        platform.channels().withdrawRetired(uuid, player, connection, route);
        assertNull(receipts.receive(player, connection, next, PackStatus.FAILED));
        assertEquals(List.of("a", "pop", "b"), events);
        timers.getFirst().run();
        assertEquals("b", receipts.receive(player, connection, next, PackStatus.LOADED).sha1());
    }

    @Test
    void retiredUuidConsumesLateTerminalAndQuitClearsPendingReconnect() throws Exception {
        var uuid = load("channels: {a: {}}").channel("a").packUuid();
        var receipts = runtime("a").getReceipts();
        var player = UUID.randomUUID();
        var connection = new Object();
        var target = new PackTarget("old", "a");
        var events = new ArrayList<String>();
        var route = new PackReceipts.Route(() -> true, () -> events.add("pop"), task -> {}, null);
        var left = UUID.randomUUID();
        var timers = new ArrayList<Runnable>();
        var pending = new PackReceipts.Route(() -> true, () -> fail("quit"), timers::add, null);
        receipts.send(player, connection, target, "a", route, () -> {});
        receipts.send(left, connection, target, "a", pending, () -> {});
        reloadChannels(Map.of(), id -> {
            platform.channels().withdrawRetired(id, player, connection, route);
            platform.channels().withdrawRetired(id, left, connection, pending);
        });
        platform.channels().receiveRetired(uuid, player, connection, PackStatus.LOADED);
        assertEquals(List.of("pop"), events);
        platform.onQuit(left);
        timers.getFirst().run();
        receipts.send(left, connection, target, "b", pending, () -> events.add("b"));
        assertEquals(List.of("pop", "b"), events);
    }

    @Test
    void retirementCallbackFailureDoesNotInterruptActivation() throws Exception {
        load("channels: {a: {}, b: {}}");
        var retired = new ArrayList<UUID>();
        reloadChannels(Map.of(), id -> {
            retired.add(id);
            throw new IllegalStateException("disconnected");
        });
        assertEquals(2, retired.size());
        assertSame(platform.channels().primary().config(), platform.config());
        assertSame(platform.channels().primary().getPublisher(), platform.publisher());
        assertEquals(Set.of("default"), platform.channels().service().channelIds());
    }

    @Test
    void startupFailureAllowsStatusAndReload() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> load("channels: ["));
        var messages = new ArrayList<String>();
        var sender = new CommandSenderRef() {
            public String getName() { return "console"; }
            public UUID getPlayerId() { return null; }
            public boolean hasPermission(String permission) { return true; }
            public void sendMessage(String message) { messages.add(message); }
        };
        var command = new RpsCommand(platform);
        for (var sub : List.of("status", "list", "check", "build", "community")) {
            command.execute(sender, List.of(sub));
            assertTrue(messages.getLast().contains("/rps reload"));
        }
        Files.writeString(dir.resolve("config.yml"), "delivery: {http: {port: 0}}\ncommunity: {enabled: false}\nwatch: {enabled: false}");
        command.execute(sender, List.of("reload"));
        assertEquals(Set.of("default"), platform.service().channelIds());
    }

    @Test
    void occupiedHttpPortPreservesPreviousRuntimeAndDownload() throws Exception {
        var result = change(load("channels: {a: {}}"), true);
        var previous = platform.channels().primary();
        try (var occupied = new java.net.ServerSocket(0)) {
            Files.writeString(dir.resolve("config.yml"), "delivery: {http: {bind: localhost, port: "
                    + occupied.getLocalPort() + "}}");
            var failure = assertThrows(IllegalArgumentException.class, platform::reload);
            assertTrue(failure.getMessage().contains("HTTP"));
            assertSame(previous, platform.channels().primary());
            assertSame(previous.config(), platform.config());
            assertSame(previous.getPublisher(), platform.publisher());
            assertTrue(previous.getPublisher().isActive());
            download(result, 200);
        }
    }

    @Test
    void changingEarlyServingRecreatesHttpEndpoint() throws Exception {
        load("startup: {serve-before-ready: false}");
        var file = platform.config().outputDir().resolve("merged.zip");
        Files.createDirectories(file.getParent());
        Files.copy(LAYER, file);
        download(platform.delivery().baseUrl(), "", 503);
        load("startup: {serve-before-ready: true}");
        download(platform.delivery().baseUrl(), Hashing.sha1Hex(file), 200);
    }

    @Test
    void extraChannelCleansOnlyOwnedStagingFiles() throws Exception {
        var channel = load("channels: {a: {}}").channel("a");
        var staging = Files.createDirectories(dir.resolve("channels/a/.rps-staging"));
        var stale = Files.createFile(staging.resolve("rps-state-123.tmp"));
        var foreign = Files.createFile(staging.resolve("keep.txt"));
        change(channel, true);
        assertFalse(Files.exists(stale));
        assertTrue(Files.exists(foreign));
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
