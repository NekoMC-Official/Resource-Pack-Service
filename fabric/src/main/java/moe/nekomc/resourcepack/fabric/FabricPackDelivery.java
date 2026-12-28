package moe.nekomc.resourcepack.fabric;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.delivery.DeliveryStatusStore;
import moe.nekomc.resourcepack.delivery.PackDelivery;
import moe.nekomc.resourcepack.delivery.ChannelDelivery;
import moe.nekomc.resourcepack.delivery.PackHttpServer;
import moe.nekomc.resourcepack.delivery.PackTarget;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import moe.nekomc.resourcepack.delivery.WatermarkService;
import moe.nekomc.resourcepack.pack.ChannelRuntime;
import moe.nekomc.resourcepack.pack.PackChannel;
import net.minecraft.network.protocol.common.ClientboundResourcePackPopPacket;
import net.minecraft.network.protocol.common.ClientboundResourcePackPushPacket;
import net.minecraft.network.protocol.common.ServerboundResourcePackPacket;
import net.minecraft.server.level.ServerPlayer;

/**
 * Fabric 侧的下发器：直接发 {@link ClientboundResourcePackPushPacket}，回执由 mixin 转进来。
 *
 * <p>语义与 Paper 侧保持一致：{@code announce-required} 决定包里 required 标记；
 * 玩家拒绝后按 {@code provider.required} 断开并用自己的文案，避免被客户端内置文案抢先。</p>
 */
public final class FabricPackDelivery implements ChannelDelivery {

    private static final String LOG_PREFIX = "[资源包] ";
    private static final String DEFAULT_REJECT =
        "<red>本服资源包为必装项。请重新进入并在提示中点“继续”下载。";

    private final FabricPlatform platform;
    private final PackHttpServer server;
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
    private volatile boolean closed;

    public FabricPackDelivery(FabricPlatform platform, ChannelRuntime runtime, PackHttpServer server) {
        this.platform = platform;
        this.server = server;
        this.runtime = runtime;
        this.channel = runtime.getChannel();
        this.receipts = runtime.getReceipts();
        var config = runtime.config();
        this.statusFeedback = config.deliveryStatusFeedback();
        this.required = config.required();
        this.announceRequired = config.announceRequired();
        this.prompt = config.prompt();
        this.rejectMessage = config.rejectMessage().isBlank() ? DEFAULT_REJECT : config.rejectMessage();
    }

    @Override
    public String name() {
        return "本插件内置推送";
    }

    @Override
    public String detail() {
        PackHttpServer current = server;
        if (current != null && current.running()) {
            return current.bind() + ":" + current.port() + current.urlPath();
        }
        RpsConfig config = platform.config();
        if (config != null && !config.deliveryPublicUrl().isBlank()) {
            return "自定义地址 " + config.deliveryPublicUrl();
        }
        return "没有开启 HTTP 出口";
    }

    @Override
    public String baseUrl() {
        var config = platform.config();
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
            host = localAddress();
        }
        return host == null ? "" : host;
    }

    /** 取一个客户端真能连上的本机地址：优先站点内网 IPv4，其次其它非回环 IPv4，最后才回退本机名。 */
    private static String localAddress() {
        String fallback = "";
        try {
            for (java.net.NetworkInterface nic : java.util.Collections.list(java.net.NetworkInterface.getNetworkInterfaces())) {
                if (!nic.isUp() || nic.isLoopback()) {
                    continue;
                }
                for (java.net.InetAddress address : java.util.Collections.list(nic.getInetAddresses())) {
                    if (!(address instanceof java.net.Inet4Address) || address.isLoopbackAddress() || address.isLinkLocalAddress()) {
                        continue;
                    }
                    if (address.isSiteLocalAddress()) {
                        return address.getHostAddress();
                    }
                    if (fallback.isEmpty()) {
                        fallback = address.getHostAddress();
                    }
                }
            }
        } catch (Exception exception) {
            return "";
        }
        if (!fallback.isEmpty()) {
            return fallback;
        }
        try {
            return java.net.InetAddress.getLocalHost().getHostAddress();
        } catch (Exception exception) {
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
        platform.runOnServer(() -> {
            if (closed || platform.server() == null) return;
            for (ServerPlayer player : platform.server().getPlayerList().getPlayers()) {
                UUID id = player.getUUID();
                if (receipts.sent(id, player.connection, publication.current())) continue;
                statuses.remove(id);
                receipts.withdraw(id, player.connection, route(player, null));
            }
        });
    }

    @Override
    public int push(UUID playerId, boolean force) {
        return push(playerId, "", force);
    }

    public void setWatermark(WatermarkService service) {
        this.watermark = service;
    }

    @Override
    public WatermarkService watermark() {
        return watermark;
    }

    @Override
    public PackTarget resolve(UUID playerId, String sha1) {
        WatermarkService service = watermark;
        PackTarget current = publication.current();
        if (!current.sha1().equals(sha1)) return new PackTarget("", "");
        if (service == null || !service.enabled() || server == null) return current;
        ServerPlayer online = platform.player(playerId);
        String name = online == null ? "" : online.getGameProfile().name();
        WatermarkService.Variant variant = service.variantFor(playerId, name);
        if (variant == null) {
            return current;
        }
        return new PackTarget(server.variantUrl(channel, variant.sha1()), variant.sha1());
    }

    @Override
    public int push(UUID playerId, PackTarget target, boolean force) {
        if (target == null) {
            return 0;
        }
        if (target.url() == null || target.url().isBlank()) {
            return 0;
        }
        return send(playerId, target.url(), target.sha1() == null ? "" : target.sha1(), force);
    }

    /** 按指定摘要推送；sha1 为空时回退到最近一次发布的摘要。 */
    @Override
    public int push(UUID playerId, String sha1Override, boolean force) {
        if (playerId == null || closed || platform.player(playerId) == null) {
            return 0;
        }
        String sha1 = sha1Override == null || sha1Override.isBlank() ? publication.current().sha1() : sha1Override;
        if (sha1.isBlank()) return 0;
        PackTarget target = resolve(playerId, sha1);
        if (target == null || target.url() == null || target.url().isBlank()) {
            return 0;
        }
        return send(playerId, target.url(), target.sha1(), force);
    }

    private PackReceipts.Route route(ServerPlayer player, PackTarget target) {
        UUID id = player.getUUID();
        var connection = player.connection;
        return new PackReceipts.Route(
                () -> !closed && platform.player(id, connection) != null
                        && (target == null || publication.current() == target),
                () -> connection.send(new ClientboundResourcePackPopPacket(Optional.of(channel.uuid()))),
                task -> platform.runOnServerLater(task, PackReceipts.TIMEOUT_TICKS),
                required ? () -> {
                    if (!closed && platform.player(id, connection) != null) {
                        connection.disconnect(MiniMessages.parse(PackReceipts.RECONNECT));
                    }
                } : null);
    }

    private int send(UUID playerId, String target, String targetSha1, boolean force) {
        PackTarget current = publication.current();
        if (current.sha1().isBlank() || (!current.sha1().equals(targetSha1)
                && (watermark == null || watermark.find(targetSha1) == null))) return 0;
        var player = platform.player(playerId);
        if (player == null || closed) return 0;
        var connection = player.connection;
        var resolved = new PackTarget(target, targetSha1);
        platform.runOnServer(() -> {
            if (platform.player(playerId, connection) != null) pushNow(playerId, current, resolved);
        });
        return 1;
    }

    @Override
    public int pushNow(UUID playerId, PackTarget current, PackTarget target) {
        if (closed || current != publication.current()) return 0;
        ServerPlayer online = platform.player(playerId);
        if (online == null) {
            runtime.getPublisher().playerLeft(playerId);
            return 0;
        }
        String targetSha1 = target.sha1();
        Optional<net.minecraft.network.chat.Component> hint =
            prompt.isBlank() ? Optional.empty() : Optional.of(MiniMessages.parse(prompt));
        var connection = online.connection;
        receipts.send(playerId, connection, current, targetSha1, route(online, current), () -> {
            var player = platform.player(playerId, connection);
            if (player == null) return;
            WatermarkService service = watermark;
            String name = player.getGameProfile().name();
            if (service != null) service.record(playerId, name, targetSha1);
            platform.logger().info(LOG_PREFIX + "向玩家 " + name + " 推送资源包（必装提示=" + announceRequired + "）：" + target.url());
            connection.send(new ClientboundResourcePackPushPacket(channel.uuid(), target.url(), targetSha1, announceRequired, hint));
            statuses.record(playerId, name, PackStatus.PENDING, targetSha1);
            platform.statusChanged(playerId, name, PackStatus.PENDING, targetSha1);
        });
        return 1;
    }

    public int refresh(UUID player) {
        return push(player, false);
    }

    public PackStatus status(UUID player) {
        return statuses.status(player);
    }

    public String hashOf(UUID player) {
        return statuses.hash(player);
    }

    @Override
    public String loadedSha1(UUID player) {
        return statuses.hash(player);
    }

    @Override
    public List<DeliveryStatusStore.Entry> recent(int limit) {
        return statuses.recent(limit);
    }

    public void onQuit(UUID playerId) {
        statuses.remove(playerId);
        runtime.getPublisher().playerLeft(playerId);
    }

    /** 客户端回执：mixin 已经把我们发的包交给这里。 */
    public void onResponse(ServerPlayer player, UUID pushId, ServerboundResourcePackPacket.Action action) {
        if (player == null || action == null) {
            return;
        }
        UUID id = player.getUUID();
        if (closed || !channel.uuid().equals(pushId)) return;
        var connection = player.connection;
        var current = platform.player(id, connection);
        if (current == null) return;
        String name = current.getGameProfile().name();
        PackStatus mapped = mapStatus(action);
        var attempt = receipts.receive(id, connection, publication.current(), mapped);
        if (attempt == null) return;
        String sha1 = attempt.sha1();
        statuses.record(id, name, mapped, sha1);
        platform.statusChanged(id, name, mapped, sha1);
        var publisher = runtime.getPublisher();
        var controller = publisher == null ? null : publisher.fanoutOrNull();
        if (PackReceipts.mustDisconnect(required, mapped)) {
            if (controller != null) controller.abandon(id);
            platform.logger().warning(LOG_PREFIX + "玩家 " + name + " 未加载必装资源包：" + action);
            platform.runOnServerLater(() -> {
                if (!closed && platform.player(id, connection) != null
                        && receipts.current(id, connection, publication.current(), attempt)) {
                    connection.disconnect(MiniMessages.parse(rejectMessage));
                }
            }, 1);
            return;
        }
        if (controller != null) {
            controller.onStatus(id, mapped, sha1);
        }
        switch (action) {
            case SUCCESSFULLY_LOADED -> {
                if (statusFeedback) {
                    platform.logger().info(LOG_PREFIX + "玩家 " + name + " 已加载资源包");
                } else {
                    platform.logger().fine(LOG_PREFIX + "玩家 " + name + " 已加载资源包");
                }
            }
            case DECLINED -> {
                if (statusFeedback) {
                    platform.logger().info(LOG_PREFIX + "玩家 " + name + " 拒绝了资源包");
                    current.sendSystemMessage(MiniMessages.parse(LOG_PREFIX + "你拒绝了资源包，可在选项里重新启用"));
                } else {
                    platform.logger().fine(LOG_PREFIX + "玩家 " + name + " 拒绝了资源包");
                }
            }
            case FAILED_DOWNLOAD -> platform.logger().warning(
                LOG_PREFIX + "玩家 " + name + " 下载资源包失败：" + describeUrl());
            case INVALID_URL -> platform.logger().warning(LOG_PREFIX + "资源包地址无效：" + describeUrl());
            default -> platform.logger().fine(LOG_PREFIX + "玩家 " + name + " 回执 " + action);
        }
    }

    static PackStatus mapStatus(ServerboundResourcePackPacket.Action action) {
        return switch (action) {
            case SUCCESSFULLY_LOADED -> PackStatus.LOADED;
            case DECLINED -> PackStatus.DECLINED;
            case DISCARDED -> null;
            case FAILED_DOWNLOAD, FAILED_RELOAD -> PackStatus.FAILED;
            case INVALID_URL -> PackStatus.INVALID_URL;
            case ACCEPTED, DOWNLOADED -> PackStatus.PENDING;
        };
    }

    private String describeUrl() {
        String url = publication.current().url();
        return url.isBlank() ? "（还没有可用地址）" : url;
    }

    @Override
    public void close() {
        closed = true;
        publication.clear();
    }
}
