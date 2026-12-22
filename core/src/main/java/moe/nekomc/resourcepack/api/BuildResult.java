package moe.nekomc.resourcepack.api;

import java.util.Map;
import java.util.UUID;
import moe.nekomc.resourcepack.pack.PackChannel;

/**
 * 一次构建的不可变结果。
 *
 * @param ok         是否成功
 * @param sha1       成功时为 合成包 的 SHA-1；失败时保留上一次成功的值，可能为空串
 * @param version    成功时为本次世代号；失败时为上一次成功的世代号，可能为 0
 * @param url        成功时客户端实际可 GET 的完整地址；失败时保留上一次成功的地址
 * @param entryCount 合成包 的条目数；失败时保留上一次成功构建的值，没有则为 0
 * @param bytes      合成包 的字节数；失败时保留上一次成功构建的值，没有则为 0
 * @param revision   每次发布递增，复用缓存时不变
 * @param empty      当前已发布合法空态，没有下载地址
 * @param includedSources 本次实际合并的来源 id 与文件 SHA-1，只读
 * @param channel 发布通道 ID
 * @param packUuid 该通道使用的资源包 UUID
 * @param error      失败原因；成功时为 {@code null}
 */
public record BuildResult(
        boolean ok,
        String sha1,
        long version,
        String url,
        int entryCount,
        long bytes,
        String error,
        long revision,
        boolean empty,
        Map<String, String> includedSources,
        String channel,
        UUID packUuid) {

    public BuildResult(boolean ok, String sha1, long version, String url, int entryCount, long bytes, String error) {
        this(ok, sha1, version, url, entryCount, bytes, error, version, false, Map.of());
    }

    public BuildResult(boolean ok, String sha1, long version, String url, int entryCount, long bytes, String error,
                       long revision, boolean empty, Map<String, String> includedSources) {
        this(ok, sha1, version, url, entryCount, bytes, error, revision, empty, includedSources,
                PackChannel.DEFAULT.id(), PackChannel.DEFAULT.uuid());
    }

    public BuildResult {
        if (channel == null || channel.isBlank()) channel = PackChannel.DEFAULT.id();
        if (packUuid == null) packUuid = new PackChannel(channel).uuid();
        includedSources = empty || includedSources == null ? Map.of() : Map.copyOf(includedSources);
        sha1 = sha1 == null ? "" : sha1;
        url = url == null ? "" : url;
        error = error == null || error.isBlank() ? null : error;
    }

    /** 尚未构建过、或发布器已被替换时的结果。 */
    public static BuildResult unavailable(String reason) {
        return new BuildResult(false, "", 0L, "", 0, 0L, reason);
    }
}
