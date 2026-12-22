package moe.nekomc.resourcepack.fabric;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import moe.nekomc.resourcepack.api.PackStatus;
import moe.nekomc.resourcepack.config.RpsConfig;
import moe.nekomc.resourcepack.delivery.DeliveryStatusStore;
import moe.nekomc.resourcepack.delivery.PackDelivery;
import moe.nekomc.resourcepack.delivery.PackHttpServer;
import moe.nekomc.resourcepack.delivery.PackTarget;
import moe.nekomc.resourcepack.delivery.PackReceipts;
import moe.nekomc.resourcepack.delivery.WatermarkService;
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
public final class FabricPackDelivery implements PackDelivery, AutoCloseable {

    private static final String LOG_PREFIX = "[资源包] ";
    private static final String DEFAULT_REJECT =
        "<red>本服资源包为必装项。请重新进入并在提示中点“继续”下载。";

    private final FabricPlatform platform;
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
    private static final UUID PACK_ID = PackChannel.DEFAULT.uuid();
    private volatile PackTarget published = new PackTarget("", "");
    private volatile boolean closed;

    public FabricPackDelivery(
        FabricPlatform platform,
        PackHttpServer server,
        PackReceipts receipts,
        int joinDelayTicks,
        boolean statusFeedback,
        boolean required,
        boolean announceRequired,
        String prompt,
        String rejectMessage
    ) {
        this.platform = platform;
        this.server = server;
        this.receipts = receipts;
        this.joinDelayTicks = Math.max(0, joinDelayTicks);
        this.statusFeedback = statusFeedback;
        this.required = required;
        this.announceRequired = announceRequired;
        this.prompt = prompt == null ? "" : prompt;
        this.rejectMessage = rejectMessage == null || rejectMessage.isBlank() ? DEFAULT_REJECT : rejectMessage;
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
    public void publish(String url, String sha1) {
        if (server != null) server.publish(url, sha1);
        var next = new PackTarget(url, sha1);
        if (!next.equals(published)) published = next;
    }

    @Override
    public void resetPublication() {
        if (server != null) server.resetPublication();
        published = new PackTarget("", "");
    }

    @Override
    public void remove(UUID packUuid) {
        platform.runOnServer(() -> {
            if (closed || platform.server() == null) return;
            for (ServerPlayer player : platform.server().getPlayerList().getPlayers()) {
                UUID id = player.getUUID();
                if (receipts.sent(id, player.connection, published)) continue;
                statuses.remove(id);
                receipts.withdraw(id, player.connection, () ->
                        player.connection.send(new ClientboundResourcePackPopPacket(Optional.of(packUuid))));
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
        PackTarget current = published;
        if (!current.sha1().equals(sha1)) return new PackTarget("", "");
        if (service == null || !service.enabled() || server == null) return current;
        ServerPlayer online = platform.player(playerId);
        String name = online == null ? "" : online.getGameProfile().name();
        WatermarkService.Variant variant = service.variantFor(playerId, name);
        if (variant == null) {
            return current;
        }
        return new PackTarget(server.variantUrl(variant.sha1()), variant.sha1());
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
        if (playerId == null || closed) {
            return 0;
        }
        String sha1 = sha1Override == null || sha1Override.isBlank() ? published.sha1() : sha1Override;
        if (sha1.isBlank()) return 0;
        PackTarget target = resolve(playerId, sha1);
        if (target == null || target.url() == null || target.url().isBlank()) {
            return 0;
        }
        return send(playerId, target.url(), target.sha1(), force);
    }

    private int send(UUID playerId, String target, String targetSha1, boolean force) {
        PackTarget current = published;
        if (current.sha1().isBlank() || (!current.sha1().equals(targetSha1)
                && (watermark == null || watermark.find(targetSha1) == null))) return 0;
        Optional<net.minecraft.network.chat.Component> hint =
            prompt.isBlank() ? Optional.empty() : Optional.of(MiniMessages.parse(prompt));
        boolean needed = announceRequired;
        platform.runOnServer(() -> {
            if (closed || current != published) return;
            ServerPlayer online = platform.player(playerId);
            if (online == null) {
                var publisher = platform.publisher();
                var controller = publisher == null ? null : publisher.fanoutOrNull();
                if (controller != null) {
                    controller.playerLeft(playerId);
                }
                return;
            }
            WatermarkService service = watermark;
            if (service != null) {
                service.record(playerId, online.getGameProfile().name(), targetSha1);
            }
            platform.logger().info(LOG_PREFIX + "向玩家 " + online.getGameProfile().name() + " 推送资源包（必装提示=" + needed + "）：" + target);
            var attempt = receipts.send(playerId, online.connection, current, targetSha1,
                    () -> online.connection.send(new ClientboundResourcePackPopPacket(Optional.of(PACK_ID))),
                    () -> online.connection.send(new ClientboundResourcePackPushPacket(
                            PACK_ID, target, targetSha1, needed, hint)));
            if (attempt.isolated()) {
                statuses.remove(playerId);
                var publisher = platform.publisher();
                var controller = publisher == null ? null : publisher.fanoutOrNull();
                if (controller != null) controller.abandon(playerId);
                return;
            }
            statuses.record(playerId, online.getGameProfile().name(), PackStatus.PENDING, targetSha1);
            platform.statusChanged(playerId, online.getGameProfile().name(), PackStatus.PENDING, targetSha1);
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

    /** 玩家进服：按 join-delay 排一次推送。 */
    public void onJoin(ServerPlayer player) {
        if (closed) {
            return;
        }
        UUID id = player.getUUID();
        long delay = Math.max(1L, joinDelayTicks) * 50L;
        platform.scheduler().runAsyncTimer(delay, 0L, () -> {
            if (closed || published.sha1().isBlank() || platform.player(id) != player) return;
            var publisher = platform.publisher();
            var controller = publisher == null ? null : publisher.fanout();
            if (controller != null) {
                controller.enqueue(java.util.List.of(id), published.sha1(), true);
            } else {
                push(id, false);
            }
        });
    }

    /** 玩家下线：清掉当前状态，历史留给 /rps rejected。 */
    public void onQuit(UUID playerId) {
        statuses.remove(playerId);
        receipts.quit(playerId);
        var publisher = platform.publisher();
        var controller = publisher == null ? null : publisher.fanoutOrNull();
        if (controller != null) {
            controller.playerLeft(playerId);
        }
    }

    /** 客户端回执：mixin 已经把我们发的包交给这里。 */
    public void onResponse(ServerPlayer player, UUID pushId, ServerboundResourcePackPacket.Action action) {
        if (player == null || action == null) {
            return;
        }
        UUID id = player.getUUID();
        String name = player.getGameProfile().name();
        if (!PACK_ID.equals(pushId)) return;
        if (closed || platform.player(id) != player) return;
        PackStatus mapped = switch (action) {
            case SUCCESSFULLY_LOADED -> PackStatus.LOADED;
            case DECLINED -> PackStatus.DECLINED;
            case DISCARDED -> null;
            case FAILED_DOWNLOAD, FAILED_RELOAD -> PackStatus.FAILED;
            case INVALID_URL -> PackStatus.INVALID_URL;
            case ACCEPTED, DOWNLOADED -> PackStatus.PENDING;
        };
        var attempt = receipts.receive(id, player.connection, published, mapped);
        if (attempt == null) return;
        String sha1 = attempt.sha1();
        // 26.3 的同一次加载会从 Netty 与主线程各投递一次同样回执，重复状态只记第一次，
        // 免得重复打日志、重复触发断开排程。
        if (statuses.status(id) == mapped && java.util.Objects.equals(statuses.hash(id), sha1)) {
            return;
        }
        statuses.record(id, name, mapped, sha1);
        platform.statusChanged(id, name, mapped, sha1);
        var publisher = platform.publisher();
        var controller = publisher == null ? null : publisher.fanoutOrNull();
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
                if (required) {
                    platform.logger().warning(LOG_PREFIX + "玩家 " + name + " 拒绝了必装资源包，已排程断开");
                    platform.runOnServerLater(() -> {
                        ServerPlayer online = platform.player(id);
                        if (online != null && !closed && receipts.current(id, online.connection, published, attempt)) {
                            online.connection.disconnect(MiniMessages.parse(rejectMessage));
                        }
                    }, 1);
                } else if (statusFeedback) {
                    platform.logger().info(LOG_PREFIX + "玩家 " + name + " 拒绝了资源包");
                    player.sendSystemMessage(MiniMessages.parse(LOG_PREFIX + "你拒绝了资源包，可在选项里重新启用"));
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

    private String describeUrl() {
        String url = published.url();
        return url.isBlank() ? "（还没有可用地址）" : url;
    }

    @Override
    public void close() {
        closed = true;
        PackHttpServer current = server;
        if (current != null) {
            current.close();
        }
        published = new PackTarget("", "");
    }
}
