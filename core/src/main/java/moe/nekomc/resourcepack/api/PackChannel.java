package moe.nekomc.resourcepack.api;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** 单个通道的来源、发布与玩家状态。来源 ID 仅在本通道内唯一。 */
public interface PackChannel {
    String id();
    UUID packUuid();
    boolean register(PackSource source);
    boolean unregister(String sourceId);
    void invalidate(String sourceId);
    boolean batch(List<PackSource> upserts, Set<String> removals);
    CompletableFuture<BuildResult> batchAndRebuildAsync(
            List<PackSource> upserts, Set<String> removals, boolean forcePush);
    void rebuild(boolean forcePush);
    CompletableFuture<BuildResult> rebuildAsync(boolean forcePush);
    BuildResult snapshot();
    Set<String> sourceIds();
    long revision();
    int version();
    String url();
    String sha1();
    String lastError();
    String hashOf(UUID playerId);
    PackStatus status(UUID playerId);
    int push(UUID playerId, boolean force);
}
