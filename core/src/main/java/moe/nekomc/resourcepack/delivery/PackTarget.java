package moe.nekomc.resourcepack.delivery;

/**
 * 一次推送实际使用的下载地址与摘要。
 *
 * <p>水印开启时每个玩家拿到的摘要不同，地址也指向各自的变体；关闭时两者就是当前合成包的
 * 地址与摘要，行为与旧版本完全一致。</p>
 */
public record PackTarget(String url, String sha1) {
}
