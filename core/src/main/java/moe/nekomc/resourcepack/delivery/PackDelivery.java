package moe.nekomc.resourcepack.delivery;

import java.util.List;
import java.util.UUID;
import moe.nekomc.resourcepack.pack.PackChannel;

/**
 * 下发通道端口：把当前合成包推给某个玩家。
 *
 * <p>发布器只关心“推了几个人”，发包细节（协议、必装标记、断开策略）在适配层。</p>
 */
public interface PackDelivery {

    /**
     * @return 1 表示已发起推送，0 表示当前没有可下发的包
     */
    int push(UUID player, boolean force);

    /**
     * 解析本次实际下发的地址与摘要。水印关闭时就是当前包；开启时是该玩家的变体。
     */
    default PackTarget resolve(UUID player, String sha1) {
        return new PackTarget(PackChannel.DEFAULT.url(baseUrl(), "/pack/merged.zip", sha1), sha1 == null ? "" : sha1);
    }

    /**
     * 按已解析的目标推送；默认退回按摘要推送，保持老实现可用。
     */
    default int push(UUID player, PackTarget target, boolean force) {
        return push(player, target.sha1(), force);
    }

    /** 当前水印服务；平台没有启用时返回 null。 */
    default WatermarkService watermark() {
        return null;
    }

    /**
     * 按指定摘要推送；实现方应把它当作“本次实际发出的摘要”，回执与去重都以它为准。
     * 默认实现忽略 sha1，老平台照旧用最近一次发布的摘要。
     */
    default int push(UUID player, String sha1, boolean force) {
        return push(player, force);
    }

    /** 玩家当前已加载的包摘要；没有加载成功或平台不跟踪时返回空串。 */
    default String loadedSha1(UUID player) {
        return "";
    }

    /** 只有明确关闭内置出口时才允许完全由外部托管。 */
    static String configuredUrl(boolean enabled, PackHttpServer server, String custom) {
        if (enabled && (server == null || !server.running())) {
            throw new IllegalStateException("内置 HTTP 出口未启动，请检查监听地址和端口");
        }
        return custom == null ? "" : custom.trim();
    }

    /** 当前对外下载地址（HTTP 出口或 delivery.http.public-url）；没有可用地址时返回空串。 */
    String baseUrl();

    /** 合成成功后回调：记住最新地址与摘要，并同步 HTTP 出口的缓存标记。 */
    void publish(String url, String sha1);

    /** 首次发布失败时恢复未就绪状态，不能把它当作成功发布的空态。 */
    default void resetPublication() {
        publish("", "");
    }

    /** 空态切换后撤回在线玩家的本通道包。 */
    default void remove(UUID packUuid) {
    }

    /** 状态页上的下发方式名称。 */
    default String name() {
        return "本插件内置推送";
    }

    /** 状态页上的一行细节：监听地址与路径，或者自定义地址。 */
    default String detail() {
        return "";
    }

    /** 最近的状态记录，新的在前；平台没有记录能力时返回空表。 */
    default List<DeliveryStatusStore.Entry> recent(int limit) {
        return List.of();
    }
}
