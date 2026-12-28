package moe.nekomc.resourcepack.delivery;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import moe.nekomc.resourcepack.ResourcePackServicePlugin;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.command.CommandSenderRef;
import moe.nekomc.resourcepack.command.RpsCommand;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.core.EngineConfig;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.merge.RustPackServe;
import moe.nekomc.resourcepack.pack.ChannelManager;
import moe.nekomc.resourcepack.pack.PackChannel;
import moe.nekomc.resourcepack.platform.BukkitConfigSource;
import moe.nekomc.resourcepack.platform.Scheduler;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class PackPusherTest {
    @Test
    void joinPopsThenAddsThreePacksInOneEntityCallback(@TempDir Path dir) throws Exception {
        var yaml = new YamlConfiguration();
        yaml.loadFromString("""
                channels: {a: {required: true}, b: {required: false}}
                reconcile: {managed-channels: [a, b, absent]}
                watch: {enabled: false}
                delivery:
                  http: {enabled: false, public-url: 'https://example.org/packs'}
                  fanout: {jitter-ms: 1}
                """);
        var plan = RpsConfig.loadChannels(new BukkitConfigSource(yaml), dir, null);
        var plugin = mock(ResourcePackServicePlugin.class);
        var timers = new ArrayList<Runnable>();
        when(plugin.scheduler()).thenReturn(new Scheduler() {
            public Cancellable runAsyncNow(Runnable task) { task.run(); return () -> {}; }
            public Cancellable runAsyncTimer(long delay, long period, Runnable task) {
                assertEquals(50, period);
                timers.add(task);
                return () -> timers.remove(task);
            }
        });
        when(plugin.dataFolder()).thenReturn(dir);
        when(plugin.config()).thenReturn(plan.getActive().get("default"));
        when(plugin.logger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        var id = UUID.randomUUID();
        var player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(id);
        when(player.isOnline()).thenReturn(true);
        when(player.getName()).thenReturn("test");
        var entity = mock(EntityScheduler.class);
        when(player.getScheduler()).thenReturn(entity);
        var tasks = new ArrayDeque<Runnable>();
        when(entity.execute(eq(plugin), any(), any(), eq(1L))).thenAnswer(call -> tasks.add(call.getArgument(1)));
        var binary = Path.of(System.getenv().getOrDefault("RPS_PACK_BIN", "../rust/rps-pack/target/release/rps-pack"
                + (System.getProperty("os.name").startsWith("Windows") ? ".exe" : ""))).toAbsolutePath();
        try (var bukkit = mockStatic(Bukkit.class); var channels = new ChannelManager(plugin)) {
            bukkit.when(() -> Bukkit.getPlayer(id)).thenReturn(player);
            when(plugin.channels()).thenReturn(channels);
            channels.reload(plan, new EngineConfig(binary, 10000),
                    (runtime, http) -> new PackPusher(plugin, runtime, http), uuid -> fail());
            var layer = Path.of("../rust/rps-pack/tests/fixtures/multilayer/layer-engine-obf.zip").toAbsolutePath();
            for (var runtime : channels.all()) {
                runtime.registry().put(ZipSource.of("source", layer, 1));
                var result = runtime.getPublisher().rebuildAsync(false).get();
                assertTrue(result.ok(), result.error());
            }
            var event = mock(PlayerJoinEvent.class);
            when(event.getPlayer()).thenReturn(player);
            for (var runtime : channels.all()) ((PackPusher) runtime.delivery()).onJoin(event);
            assertEquals(1, tasks.size());
            tasks.remove().run();
            assertEquals(1, timers.size());
            Thread.sleep(5);
            timers.getFirst().run();
            assertEquals(1, tasks.size());
            verify(player, never()).removeResourcePack(any());
            tasks.remove().run();
            var order = inOrder(player);
            order.verify(player).removeResourcePack(new PackChannel("absent").uuid());
            for (var runtime : channels.all()) {
                order.verify(player).addResourcePack(eq(runtime.getChannel().uuid()), eq(runtime.delivery().current().url()),
                        any(byte[].class), anyString(), anyBoolean());
                assertEquals(PackStatus.PENDING, runtime.delivery().status(id));
            }
            for (var runtime : channels.all()) {
                tasks.clear();
                var response = mock(PlayerResourcePackStatusEvent.class);
                when(response.getPlayer()).thenReturn(player);
                when(response.getID()).thenReturn(runtime.getChannel().uuid());
                when(response.getStatus()).thenReturn(runtime.config().required() ? Status.DECLINED : Status.SUCCESSFULLY_LOADED);
                ((PackPusher) runtime.delivery()).onStatus(response);
                assertEquals(runtime.config().required() ? PackStatus.DECLINED : PackStatus.LOADED, runtime.delivery().status(id));
                assertEquals(0, runtime.getPublisher().fanout().stats().getInflight());
                if (runtime.config().required()) tasks.removeLast().run();
            }
            verify(player).kick(any(net.kyori.adventure.text.Component.class));
            tasks.clear();
            when(plugin.publisher()).thenReturn(channels.primary().getPublisher());
            when(plugin.delivery()).thenReturn((PackPusher) channels.primary().delivery());
            var sender = mock(CommandSenderRef.class);
            when(sender.hasPermission(anyString())).thenReturn(true);
            when(sender.getPlayerId()).thenReturn(id);
            assertTrue(new RpsCommand(plugin).execute(sender, List.of("push", "force")));
            assertEquals(1, tasks.size());
            tasks.remove().run();
            verify(player, times(2)).addResourcePack(eq(PackChannel.DEFAULT.uuid()), anyString(), any(byte[].class),
                    anyString(), anyBoolean());
            verify(player, times(4)).addResourcePack(any(), anyString(), any(byte[].class), anyString(), anyBoolean());
        } finally {
            RustPackServe.close(binary);
        }
        assertTrue(timers.isEmpty());
    }

    @Test
    void optionalClientPromptStillEnforcesServerRequirement() {
        var yaml = new YamlConfiguration();
        yaml.set("provider.required", true);
        yaml.set("provider.announce-required", false);
        var source = new BukkitConfigSource(yaml);
        var config = RpsConfig.load(source, Path.of("."), null);
        assertFalse(config.announceRequired());
        for (var status : Status.values()) {
            boolean reject = switch (status) {
                case DECLINED, FAILED_DOWNLOAD, FAILED_RELOAD, INVALID_URL -> true;
                default -> false;
            };
            assertEquals(reject, PackReceipts.mustDisconnect(config.required(), PackPusher.mapStatus(status)), status.name());
        }
    }
}
