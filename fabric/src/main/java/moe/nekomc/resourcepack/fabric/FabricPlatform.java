package moe.nekomc.resourcepack.fabric;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.command.CommandHost;
import moe.nekomc.resourcepack.config.CommunityBundle;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.core.EngineConfig;
import moe.nekomc.resourcepack.core.SourceRegistry;
import moe.nekomc.resourcepack.core.StateStore;
import moe.nekomc.resourcepack.core.ZipSource;
import moe.nekomc.resourcepack.delivery.PackDelivery;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import moe.nekomc.resourcepack.pack.ChannelManager;
import moe.nekomc.resourcepack.pack.CommunityUpdater;
import moe.nekomc.resourcepack.api.ResourcePackService;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import java.util.Optional;
import moe.nekomc.resourcepack.pack.PackHost;
import moe.nekomc.resourcepack.pack.PackPublisher;
import moe.nekomc.resourcepack.pack.RemoteUpdateResult;
import moe.nekomc.resourcepack.pack.SelectionContext;
import moe.nekomc.resourcepack.platform.PlayerRef;
import moe.nekomc.resourcepack.platform.Scheduler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import org.yaml.snakeyaml.Yaml;

/**
 * Fabric 侧的宿主：把内核需要的端口全部落到 MinecraftServer 上。
 *
 * <p>生命周期只有三步：{@link #attach} 绑定服务端、{@link #reload} 按配置重建一遍内核、
 * {@link #tick} 每个 tick 推进自己的调度器。与 Paper 的 reload 顺序保持一致，
 * 两边行为差异要能在这里逐行对上。</p>
 */
public final class FabricPlatform implements PackHost, CommandHost {

    private final Logger logger;
    private final Path dataFolder;
    private final Path serverRoot;
    private final TickScheduler scheduler;

    private volatile MinecraftServer server;
    private final ChannelManager channels = new ChannelManager(this);
    private volatile CommunityUpdater communityUpdater;
    private volatile Scheduler.Cancellable remoteTask;
    private volatile String communityRemoteMessage = "";
    private volatile long communityRemoteLastCheck;

    public FabricPlatform(Logger logger, Path dataFolder, Path serverRoot) {
        this.logger = logger;
        this.scheduler = new TickScheduler(logger);
        this.dataFolder = dataFolder.toAbsolutePath().normalize();
        this.serverRoot = serverRoot.toAbsolutePath().normalize();
    }

    /** 服务端启动完成：拿到 server 实例并做第一次装配。 */
    public void attach(MinecraftServer minecraftServer) {
        this.server = minecraftServer;
        this.scheduler.attach(minecraftServer);
        reload();
    }

    /** 每个 tick 推一次调度器。 */
    public void tick() {
        scheduler.tick();
    }

    public MinecraftServer server() {
        return server;
    }

    // ---------------------------------------------------------------- PackHost

    @Override
    public Logger logger() {
        return logger;
    }

    @Override
    public Path dataFolder() {
        return dataFolder;
    }

    @Override
    public RpsConfig config() {
        var runtime = channels.primaryOrNull();
        return runtime == null ? null : runtime.config();
    }

    @Override
    public SourceRegistry registry() {
        return channels.primary().registry();
    }

    @Override
    public StateStore stateStore() {
        return channels.primary().stateStore();
    }

    @Override
    public PackDelivery delivery() {
        var runtime = channels.primaryOrNull();
        return runtime == null ? null : runtime.delivery();
    }

    @Override
    public EngineConfig engineConfig() {
        return channels.primary().engineConfig();
    }

    @Override
    public Scheduler scheduler() {
        return scheduler;
    }

    @Override
    public List<PlayerRef> onlinePlayers() {
        MinecraftServer current = server;
        if (current == null) {
            return List.of();
        }
        List<PlayerRef> players = new ArrayList<>();
        for (ServerPlayer player : current.getPlayerList().getPlayers()) {
            players.add(new FabricPlayerRef(player));
        }
        return players;
    }

    // ------------------------------------------------------------- CommandHost

    @Override
    public Path serverRoot() {
        return serverRoot;
    }

    @Override
    public PackPublisher publisher() {
        var runtime = channels.primaryOrNull();
        return runtime == null ? null : runtime.getPublisher();
    }

    @Override
    public List<Path> conflictScanRoots() {
        // mod 的配置都在 config/ 下（TOML 居多），扫描根就是它自己。
        return List.of(FabricLoader.getInstance().getConfigDir());
    }

    @Override
    public synchronized void reload() {
        ensureConfigFile();
        var source = readConfig();
        var plan = RpsConfig.loadChannels(source, serverRoot, dataFolder.resolve("community"));
        channels.reload(plan, EngineConfig.load(source, dataFolder),
                (runtime, http) -> new FabricPackDelivery(this, runtime, http), uuid -> {
                    if (server == null) return;
                    for (var player : server.getPlayerList().getPlayers()) {
                        UUID id = player.getUUID();
                        var connection = player.connection;
                        channels.withdrawRetired(uuid, id, connection, new PackReceipts.Route(
                                () -> player(id, connection) != null,
                                () -> pop(connection, uuid), task -> runOnServerLater(task, PackReceipts.TIMEOUT_TICKS), null));
                    }
                });
        try {
            refreshCommunity(false);
        } catch (RuntimeException error) {
            logger.warning("[ResourcePackService] 社区包刷新失败：" + error.getMessage());
        }
        channels.rebuild();
        try {
            startRemote();
        } catch (RuntimeException error) {
            logger.warning("[ResourcePackService] 社区远端更新启动失败：" + error);
        }
    }

    public ResourcePackService service() {
        return channels.service();
    }

    public ChannelManager channels() {
        return channels;
    }

    private void ensureConfigFile() {
        Path file = dataFolder.resolve("config.yml");
        if (Files.isRegularFile(file)) {
            return;
        }
        try {
            Files.createDirectories(dataFolder);
            try (var stream = FabricPlatform.class.getResourceAsStream("/config.yml")) {
                if (stream == null) {
                    logger.warning("[ResourcePackService] 缺少内置 config.yml，按默认值运行");
                    return;
                }
                Files.copy(stream, file);
            }
        } catch (IOException error) {
            logger.warning("[ResourcePackService] 写入默认 config.yml 失败：" + error.getMessage());
        }
    }

    private FabricConfigSource readConfig() {
        Path file = dataFolder.resolve("config.yml");
        if (!Files.isRegularFile(file)) {
            throw new IllegalArgumentException("config.yml 缺失或根节点不是映射");
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            var options = new org.yaml.snakeyaml.LoaderOptions();
            options.setAllowDuplicateKeys(false);
            Object loaded = new Yaml(new org.yaml.snakeyaml.constructor.SafeConstructor(options)).load(reader);
            if (loaded instanceof java.util.Map<?, ?> map) {
                return new FabricConfigSource(map);
            }
            throw new IllegalArgumentException("config.yml 缺失或根节点不是映射");
        } catch (Exception error) {
            // 解析失败不能静默回默认值：一次缩进错误就会把整份服务器配置悄悄清空。
            throw new IllegalArgumentException("config.yml 解析失败：" + error.getMessage(), error);
        }
    }

    public void refreshCommunity(boolean rebuild) {
        var runtime = channels.primaryOrNull();
        if (runtime == null) return;
        PackPublisher current = runtime.getPublisher();
        RpsConfig snapshot = runtime.config();
        if (!snapshot.communityEnabled()) {
            boolean changed = current.setCommunitySources(List.of());
            if (rebuild && changed) {
                current.rebuild(false);
            }
            return;
        }
        SelectionContext context = selectionContext(snapshot);
        List<ZipSource> sources;
        try {
            sources = new CommunityBundle(
                snapshot.communityDir(),
                snapshot.communityPriority(),
                context.installed(),
                context.minecraftVersion(),
                context.packFormat(),
                context.pluginVersion(),
                message -> logger.info(message)).load();
        } catch (Throwable error) {
            logger.warning("[ResourcePackService] 社区资源包读取失败，本次按空集合处理：" + error.getMessage());
            sources = List.of();
        }
        boolean changed = current.setCommunitySources(sources);
        if (rebuild && changed) {
            current.rebuild(false);
        }
    }

    private SelectionContext selectionContext(RpsConfig snapshot) {
        String minecraft = snapshot.communityMinecraft();
        if (minecraft == null || minecraft.isBlank()) {
            MinecraftServer current = server;
            minecraft = current == null ? "26.3" : current.getServerVersion();
        }
        return new SelectionContext(
            this::isModInstalled,
            this::modVersion,
            minecraft,
            snapshot.communityPackFormat());
    }

    private boolean isModInstalled(String modId) {
        if (modId == null || modId.isBlank()) {
            return false;
        }
        return FabricLoader.getInstance().isModLoaded(modId);
    }

    private String modVersion(String modId) {
        if (modId == null || modId.isBlank()) {
            return null;
        }
        return FabricLoader.getInstance().getModContainer(modId)
            .map(container -> container.getMetadata().getVersion().getFriendlyString())
            .orElse(null);
    }

    private void startRemote() {
        stopRemote();
        RpsConfig snapshot = config();
        if (snapshot == null || !snapshot.communityRemoteEnabled()) {
            return;
        }
        java.net.URI index;
        try {
            index = java.net.URI.create(snapshot.communityIndexUrl());
        } catch (IllegalArgumentException error) {
            communityRemoteMessage = "索引地址无效：" + error.getMessage();
            logger.severe("[ResourcePackService] " + communityRemoteMessage);
            return;
        }
        CommunityUpdater updater = new CommunityUpdater(
            snapshot.communityDir(),
            index,
            snapshot.communityRequireHttps(),
            snapshot.communityTimeoutMs(),
            snapshot.communityMaxPackBytes(),
            snapshot.communityPinSha1(),
            selectionContext(snapshot),
            message -> logger.info(message));
        this.communityUpdater = updater;
        long periodMillis = Math.max(5L, snapshot.communityIntervalMinutes()) * 60_000L;
        this.remoteTask = scheduler.runAsyncTimer(30_000L, periodMillis, () -> runRemoteUpdate(false));
        this.communityRemoteMessage = "等待首次检查";
    }

    private void stopRemote() {
        Scheduler.Cancellable task = this.remoteTask;
        this.remoteTask = null;
        if (task != null) {
            task.cancel();
        }
        CommunityUpdater updater = this.communityUpdater;
        this.communityUpdater = null;
        if (updater != null) {
            try {
                updater.close();
            } catch (Throwable error) {
                logger.warning("[ResourcePackService] 关闭社区更新器时出错：" + error.getMessage());
            }
        }
    }

    private void runRemoteUpdate(boolean force) {
        CommunityUpdater updater = this.communityUpdater;
        if (updater == null) {
            return;
        }
        try {
            RemoteUpdateResult result = updater.update(force);
            if (this.communityUpdater != updater) {
                return;
            }
            this.communityRemoteMessage = result.getMessage();
            this.communityRemoteLastCheck = System.currentTimeMillis();
            if (result.getChanged()) {
                runOnServer(() -> {
                    if (this.communityUpdater == updater) {
                        refreshCommunity(true);
                    }
                });
            }
        } catch (Throwable error) {
            if (this.communityUpdater != updater) {
                return;
            }
            this.communityRemoteMessage = "更新失败：" + error.getMessage();
            this.communityRemoteLastCheck = System.currentTimeMillis();
            logger.warning("[ResourcePackService] " + communityRemoteMessage);
        }
    }

    @Override
    public boolean updateCommunity(boolean force) {
        if (communityUpdater == null) {
            return false;
        }
        scheduler.runAsyncNow(() -> runRemoteUpdate(force));
        return true;
    }

    @Override
    public String communityRemoteStatus() {
        RpsConfig snapshot = config();
        if (snapshot == null || !snapshot.communityRemoteEnabled()) {
            return "未启用";
        }
        String base = "已启用 · 每 " + snapshot.communityIntervalMinutes() + " 分钟 · "
            + snapshot.communityIndexUrl();
        if (communityRemoteLastCheck > 0L) {
            String at = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault())
                .format(Instant.ofEpochMilli(communityRemoteLastCheck));
            base += " · 上次检查 " + at;
        }
        if (communityRemoteMessage != null && !communityRemoteMessage.isBlank()) {
            base += " · " + communityRemoteMessage;
        }
        return base;
    }

    // ------------------------------------------------------------- 主线程工具

    /** 切回服务端线程执行；服务端还没起来时直接跑。 */
    public void runOnServer(Runnable task) {
        MinecraftServer current = server;
        if (current == null) {
            task.run();
            return;
        }
        current.executeIfPossible(task);
    }

    /** 若干 tick 后回主线程执行。 */
    public void runOnServerLater(Runnable task, int ticks) {
        scheduler.runOnServerLater(task, ticks);
    }

    public ServerPlayer player(UUID id) {
        MinecraftServer current = server;
        return current == null ? null : current.getPlayerList().getPlayer(id);
    }

    /** 重生会替换玩家对象，只有重新登录才会换连接。 */
    ServerPlayer player(UUID id, ServerGamePacketListenerImpl connection) {
        ServerPlayer current = player(id);
        return current != null && current.connection == connection ? current : null;
    }

    /** 状态变化：目前只写日志，页面与命令读 {@link FabricPackDelivery}。 */
    public void statusChanged(UUID playerId, String playerName, PackStatus status, String sha1) {
        logger.fine("[ResourcePackService] " + playerName + " 状态 " + status + " sha1=" + sha1);
    }

    private static void pop(ServerGamePacketListenerImpl connection, UUID uuid) {
        connection.send(new ClientboundResourcePackPopPacket(Optional.of(uuid)));
    }

    public void onJoin(ServerPlayer player) {
        RpsConfig config = config();
        if (config == null) return;
        UUID id = player.getUUID();
        var connection = player.connection;
        runOnServerLater(() -> {
            if (player(id, connection) == null) return;
            channels.join(id, uuid -> pop(connection, uuid), batch -> runOnServer(() -> {
                if (player(id, connection) != null) batch.run();
                else batch.cancel();
            }));
        }, config.deliveryJoinDelayTicks());
    }

    public void onQuit(UUID playerId) {
        channels.quit(playerId);
        for (var runtime : channels.all()) ((FabricPackDelivery) runtime.delivery()).onQuit(playerId);
    }

    /** 客户端回执（由 mixin 转进来）。 */
    public void onResponse(ServerPlayer player, UUID pushId, net.minecraft.network.protocol.common.ServerboundResourcePackPacket.Action action) {
        for (var runtime : channels.all()) {
            if (runtime.getChannel().uuid().equals(pushId)) {
                ((FabricPackDelivery) runtime.delivery()).onResponse(player, pushId, action);
                return;
            }
        }
        if (player != null && action != null && player(player.getUUID(), player.connection) != null) {
            channels.receiveRetired(pushId, player.getUUID(), player.connection, FabricPackDelivery.mapStatus(action));
        }
    }

    public void shutdown() {
        channels.close();
        stopRemote();
        scheduler.shutdown();
    }
}
