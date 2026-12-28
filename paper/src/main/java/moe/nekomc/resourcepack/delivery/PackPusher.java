package moe.nekomc.resourcepack.delivery;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.UUID;
import moe.nekomc.resourcepack.ResourcePackServicePlugin;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.delivery.PackDelivery;
import moe.nekomc.resourcepack.api.PackStatusEvent;
import moe.nekomc.resourcepack.pack.ChannelRuntime;
import moe.nekomc.resourcepack.pack.PackChannel;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;

/**
 * 本插件自己的下发通道：内置 HTTP 出口 + Folia 实体调度器推送 + 客户端回执处理。
 *
 * <p>这里只做“平台边界”的事：事件监听、玩家线程调度、addResourcePack 调用、断开与提示。
 * 地址从哪来、ETag 怎么算，都在 {@link PackHttpServer}；什么时候该推，在发布器。</p>
 */
public final class PackPusher implements Listener, ChannelDelivery {

    private static final String LOG_PREFIX = "[资源包] ";
    private static final String DEFAULT_REJECT = "<red>本服资源包为必装项。请重新进入并在提示中点“是”，"
            + "或在 选项 → 资源包 中把服务器资源包设为“已启用”。</red>";

    private final ResourcePackServicePlugin plugin;
    private final PackHttpServer server;
    private final int joinDelayTicks;
    private final boolean statusFeedback;
    private final boolean required;
    private final boolean announceRequired;
    private final String prompt;
    private final String rejectMessage;

    private final DeliveryStatusStore statuses = new DeliveryStatusStore();
    private volatile WatermarkService watermark;
    private final PackReceipts receipts;

    private final ChannelRuntime runtime;
    private final PackChannel channel;
    private final Publication publication = new Publication();

    public PackPusher(ResourcePackServicePlugin plugin, ChannelRuntime runtime, PackHttpServer server) {
        this.plugin = plugin;
        this.server = server;
        this.runtime = runtime;
        this.channel = runtime.getChannel();
        this.receipts = runtime.getReceipts();
        var config = runtime.config();
        this.joinDelayTicks = config.deliveryJoinDelayTicks();
        this.statusFeedback = config.deliveryStatusFeedback();
        this.required = config.required();
        this.announceRequired = config.announceRequired();
        this.prompt = config.prompt();
        this.rejectMessage = config.rejectMessage().isBlank() ? DEFAULT_REJECT : config.rejectMessage();
    }

    private boolean listening;

    public void listen() {
        if (listening) return;
        plugin.getServer().getPluginManager().registerEvents(this, plugin);
        listening = true;
    }

    /** 状态页上的下发方式名称。 */
    public String name() {
        return "本插件内置推送";
    }

    /** 状态页上的一行细节：监听地址与路径，或者自定义地址。 */
    public String detail() {
        PackHttpServer current = server;
        if (current != null && current.running()) {
            return current.bind() + ":" + current.port() + current.urlPath();
        }
        String custom = plugin.config() == null ? "" : plugin.config().deliveryPublicUrl();
        if (!custom.isBlank()) {
            return "自定义地址 " + custom;
        }
        return "没有开启 HTTP 出口";
    }

    /** 下载地址：优先配置里的 public-url，否则按实际监听端口拼一个。 */
    public String baseUrl() {
        var config = plugin.config();
        if (config == null) return "";
        String custom = PackDelivery.configuredUrl(config.deliveryHttpEnabled(), server, config.deliveryPublicUrl());
        if (!custom.isBlank()) return custom;
        PackHttpServer current = server;
        if (current == null || !current.running()) {
            return "";
        }
        String host = resolveHost(current.bind());
        if (host.isEmpty()) {
            return "";
        }
        if (host.indexOf(':') >= 0 && !host.startsWith("[")) {
            host = "[" + host + "]";
        }
        return "http://" + host + ":" + current.port() + current.urlPath();
    }

    private static String resolveHost(String bind) {
        String host = bind == null ? "" : bind.trim();
        if (host.isEmpty() || "0.0.0.0".equals(host) || "::".equals(host) || "[::]".equals(host)) {
            host = Bukkit.getIp();
        }
        if (host != null && !host.isBlank()) {
            return host.trim();
        }
        try {
            return InetAddress.getLocalHost().getHostAddress();
        } catch (UnknownHostException exception) {
            return "";
        }
    }

    @Override
    public PackTarget current() {
        return publication.current();
    }

    @Override
    public Runnable prepare(String url, String sha1) {
        return publication.prepare(server, channel, url, sha1);
    }

    @Override
    public void remove(UUID packUuid) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.getScheduler().execute(plugin, () -> {
                UUID id = player.getUniqueId();
                if (!player.isOnline() || !runtime.getPublisher().isActive() || receipts.sent(id, player, publication.current())) return;
                statuses.remove(id);
                receipts.withdraw(id, player, route(player, null));
            }, null, 1L);
        }
    }

    /**
     * 向一个在线玩家推送；返回排程数（0 表示没地址或玩家不在线）。
     *
     * <p>force 表示调用方要求重新推送；服务端不按 sha1 去重，同摘要也会重新调用
     * {@code addResourcePack}，客户端可命中缓存而不弹确认。客户端的“必需”标记只来自
     * {@code provider.announce-required}，与 force 无关：必需包由服务端在收到 DECLINED 后按
     * {@code provider.reject-message} 断开，避免被客户端内置文案抢先。</p>
     */
    public int push(UUID player, boolean force) {
        return push(player, "", force);
    }

    public void setWatermark(WatermarkService service) {
        this.watermark = service;
    }

    @Override
    public WatermarkService watermark() {
        return watermark;
    }

    @Override
    public PackTarget resolve(UUID player, String sha1) {
        WatermarkService service = watermark;
        PackTarget current = publication.current();
        if (!current.sha1().equals(sha1)) return new PackTarget("", "");
        if (service == null || !service.enabled() || server == null) return current;
        Player online = Bukkit.getPlayer(player);
        String name = online == null ? "" : online.getName();
        WatermarkService.Variant variant = service.variantFor(player, name);
        if (variant == null) {
            return current;
        }
        return new PackTarget(server.variantUrl(channel, variant.sha1()), variant.sha1());
    }

    @Override
    public int push(UUID player, PackTarget target, boolean force) {
        if (target == null) {
            return 0;
        }
        if (target.url() == null || target.url().isBlank()) {
            return 0;
        }
        return send(player, target.url(), target.sha1() == null ? "" : target.sha1(), force);
    }

    /** 按指定摘要推送；sha1 为空时回退到最近一次发布的摘要。 */
    @Override
    public int push(UUID player, String sha1Override, boolean force) {
        if (player == null) {
            return 0;
        }
        Player online = Bukkit.getPlayer(player);
        if (online == null || !online.isOnline()) {
            return 0;
        }
        String sha1 = sha1Override == null || sha1Override.isBlank() ? publication.current().sha1() : sha1Override;
        if (sha1.isBlank()) return 0;
        PackTarget target = resolve(player, sha1);
        if (target == null || target.url() == null || target.url().isBlank()) {
            return 0;
        }
        return send(player, target.url(), target.sha1(), force);
    }

    private PackReceipts.Route route(Player player, PackTarget target) {
        return new PackReceipts.Route(
                () -> player.isOnline() && runtime.getPublisher().isActive() && (target == null || publication.current() == target),
                () -> player.removeResourcePack(channel.uuid()),
                task -> player.getScheduler().execute(plugin, task, null, PackReceipts.TIMEOUT_TICKS),
                required ? () -> {
                    if (player.isOnline() && runtime.getPublisher().isActive()) player.kick(Component.text(PackReceipts.RECONNECT));
                } : null);
    }

    private int send(UUID player, String target, String targetSha1, boolean force) {
        PackTarget current = publication.current();
        if (current.sha1().isBlank() || (!current.sha1().equals(targetSha1)
                && (watermark == null || watermark.find(targetSha1) == null))) return 0;
        Player online = Bukkit.getPlayer(player);
        if (online == null || !online.isOnline()) {
            return 0;
        }
        var resolved = new PackTarget(target, targetSha1);
        online.getScheduler().execute(plugin, () -> sendNow(online, current, resolved), null, 1L);
        return 1;
    }

    @Override
    public int pushNow(UUID player, PackTarget current, PackTarget target) {
        return sendNow(Bukkit.getPlayer(player), current, target);
    }

    private int sendNow(Player online, PackTarget current, PackTarget target) {
        if (online == null || !online.isOnline() || current != publication.current() || !runtime.getPublisher().isActive()) return 0;
        UUID player = online.getUniqueId();
        String targetSha1 = target.sha1();
        byte[] hash = Sha1Hex.toBytes(targetSha1);
        // provider.announce-required 决定是否把“必需”标记交给客户端：
        //   false（默认）——客户端只当可选包（Yes/No），拒绝后由服务端按 provider.required 断开，
        //            这样 provider.reject-message 一定是我们自己的文案。
        //   true ——客户端收到 required=true：连“已禁用”档位也会弹必装框（Proceed / Disconnect）；
        //            拒绝时客户端会先用它自己的文案断开，reject-message 只作服务端兜底。
        boolean needed = announceRequired;
        String hint = prompt;
        receipts.send(player, online, current, targetSha1, route(online, current), () -> {
            WatermarkService service = watermark;
            if (service != null) service.record(player, online.getName(), targetSha1);
            online.addResourcePack(channel.uuid(), target.url(), hash, hint, needed);
            statuses.record(player, online.getName(), PackStatus.PENDING, targetSha1);
            fire(online, PackStatus.PENDING, targetSha1);
        });
        return 1;
    }

    /** 让玩家重新加载一次资源包；不需要强制时由调用方传 false。 */
    public int refresh(UUID player) {
        return push(player, false);
    }

    /** 玩家当前状态；未知返回 UNKNOWN。 */
    public PackStatus status(UUID player) {
        return statuses.status(player);
    }

    /** 玩家成功加载时使用的 SHA-1；没有则 null。 */
    public String hashOf(UUID player) {
        return statuses.hash(player);
    }

    @Override
    public String loadedSha1(UUID player) {
        return statuses.hash(player);
    }

    /** 最近的状态，新的在前。 */
    public List<DeliveryStatusStore.Entry> recent(int limit) {
        return statuses.recent(limit);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        if (!"default".equals(channel.id())) return;
        Player player = event.getPlayer();
        player.getScheduler().execute(plugin, () -> {
            if (player.isOnline()) plugin.channels().join(player.getUniqueId(), player::removeResourcePack,
                    batch -> {
                        if (!player.getScheduler().execute(plugin, () -> {
                            if (player.isOnline()) batch.run();
                            else batch.cancel();
                        }, batch::cancel, 1L)) batch.cancel();
                    });
        }, null, Math.max(1L, joinDelayTicks));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID player = event.getPlayer().getUniqueId();
        statuses.remove(player);
        if ("default".equals(channel.id())) plugin.channels().quit(player);
        runtime.getPublisher().playerLeft(player);
    }

    @EventHandler
    public void onStatus(PlayerResourcePackStatusEvent event) {
        Player player = event.getPlayer();
        PlayerResourcePackStatusEvent.Status status = event.getStatus();
        if (!channel.uuid().equals(event.getID())) {
            if ("default".equals(channel.id()) && player.isOnline()) {
                plugin.channels().receiveRetired(event.getID(), player.getUniqueId(), player, mapStatus(status));
            }
            return;
        }
        if (!runtime.getPublisher().isActive() || !player.isOnline()) return;
        PackStatus mapped = mapStatus(status);
        var attempt = receipts.receive(player.getUniqueId(), player, publication.current(), mapped);
        if (attempt == null) return;
        String sha1 = attempt.sha1();
        statuses.record(player.getUniqueId(), player.getName(), mapped, sha1);
        fire(player, mapped, sha1);
        var current = runtime.getPublisher();
        var controller = current == null ? null : current.fanoutOrNull();
        if (PackReceipts.mustDisconnect(required, mapped)) {
            if (controller != null) controller.abandon(player.getUniqueId());
            plugin.getLogger().warning(LOG_PREFIX + "玩家 " + player.getName() + " 未加载必装资源包：" + status);
            player.getScheduler().execute(plugin, () -> {
                if (player.isOnline() && runtime.getPublisher().isActive()
                        && receipts.current(player.getUniqueId(), player, publication.current(), attempt)) {
                    player.kick(MiniMessage.miniMessage().deserialize(rejectMessage));
                }
            }, null, 1L);
            return;
        }
        if (controller != null) controller.onStatus(player.getUniqueId(), mapped, sha1);
        switch (status) {
            case SUCCESSFULLY_LOADED -> {
                if (statusFeedback) {
                    plugin.getLogger().info(LOG_PREFIX + "玩家 " + player.getName() + " 已加载资源包");
                } else {
                    plugin.getLogger().fine(LOG_PREFIX + "玩家 " + player.getName() + " 已加载资源包");
                }
            }
            case DECLINED -> {
                if (statusFeedback) {
                    plugin.getLogger().info(LOG_PREFIX + "玩家 " + player.getName() + " 拒绝了资源包");
                    player.sendMessage(Component.text(LOG_PREFIX + "你拒绝了资源包，可在选项里重新启用", NamedTextColor.YELLOW));
                } else {
                    plugin.getLogger().fine(LOG_PREFIX + "玩家 " + player.getName() + " 拒绝了资源包");
                }
            }
            case FAILED_DOWNLOAD -> plugin.getLogger().warning(
                    LOG_PREFIX + "玩家 " + player.getName() + " 下载资源包失败：" + describeUrl());
            case INVALID_URL -> plugin.getLogger().warning(
                    LOG_PREFIX + "资源包地址无效：" + describeUrl());
            default -> plugin.getLogger().fine(LOG_PREFIX + "玩家 " + player.getName() + " 回执 " + status);
        }
    }

    private void fire(Player player, PackStatus status, String sha1) {
        PackStatusEvent event = new PackStatusEvent(player.getUniqueId(), status, sha1, channel.id(), channel.uuid());
        player.getScheduler().execute(plugin,
                () -> Bukkit.getPluginManager().callEvent(event),
                null,
                1L);
    }

    static PackStatus mapStatus(PlayerResourcePackStatusEvent.Status status) {
        return switch (status) {
            case SUCCESSFULLY_LOADED -> PackStatus.LOADED;
            case DECLINED -> PackStatus.DECLINED;
            case FAILED_DOWNLOAD, FAILED_RELOAD -> PackStatus.FAILED;
            case INVALID_URL -> PackStatus.INVALID_URL;
            case ACCEPTED, DOWNLOADED -> PackStatus.PENDING;
            default -> null;
        };
    }

    private String describeUrl() {
        String url = publication.current().url();
        return url.isBlank() ? "（还没有可用地址）" : url;
    }

    /** 只注销本通道监听，共享出口由通道管理器关闭。 */
    @Override
    public void close() {
        HandlerList.unregisterAll(this);
        publication.clear();
    }
}
