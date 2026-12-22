package moe.nekomc.resourcepack.pack

import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.function.Supplier
import moe.nekomc.resourcepack.api.BuildResult
import moe.nekomc.resourcepack.api.PackSource
import moe.nekomc.resourcepack.api.PackStatus
import moe.nekomc.resourcepack.api.ResourcePackService
import moe.nekomc.resourcepack.core.SourceRegistry
import moe.nekomc.resourcepack.core.ZipSource

/**
 * 对外的 {@link ResourcePackService} 实现：登记插件递过来的来源，其余全部转给插件。
 *
 * 这里刻意不缓存构建结果——版本、地址、摘要都以发布器为准，避免两边各存一份对不上。
 */
class RegisteredSources @JvmOverloads constructor(
    private val registry: Supplier<SourceRegistry>,
    private val host: Host,
    private val identity: Supplier<PackChannel> = Supplier { PackChannel.DEFAULT },
    private val channels: Supplier<Map<String, RegisteredSources>>? = null
) : ResourcePackService {

    override fun id(): String = identity.get().id()
    override fun packUuid(): UUID = identity.get().uuid()
    override fun channelIds(): Set<String> = java.util.Set.copyOf(channels?.get()?.keys ?: setOf(id()))
    override fun channel(channelId: String?): RegisteredSources =
        channels?.get()?.get(channelId) ?: if (channels == null && channelId == id()) this
        else throw IllegalArgumentException("通道未启用：$channelId")

    override fun register(source: PackSource?): Boolean =
        source != null && batch(listOf(source), emptySet())

    override fun unregister(id: String): Boolean {
        if (!host.active() || id.isBlank() || !registry.get().updateDynamic(emptyMap(), setOf(id))) return false
        host.rebuild(false)
        return true
    }

    override fun batch(upserts: List<PackSource>, removals: Set<String>): Boolean {
        if (!host.active() || (upserts.isEmpty() && removals.isEmpty())) return false
        if (!applyBatch(upserts, removals)) return false
        host.rebuild(false)
        return true
    }

    override fun batchAndRebuildAsync(
        upserts: List<PackSource>, removals: Set<String>, forcePush: Boolean
    ): CompletableFuture<BuildResult> {
        if (!host.active()) return CompletableFuture.completedFuture(host.snapshot())
        if (upserts.isEmpty() && removals.isEmpty()) {
            return if (forcePush) host.rebuildAsync(true) else CompletableFuture.completedFuture(host.snapshot())
        }
        if (!applyBatch(upserts, removals)) {
            return CompletableFuture.completedFuture(BuildResult(false, "", 0, "", 0, 0, "来源批次无效：检查 id、文件及重复项",
                0, false, emptyMap(), id(), packUuid()))
        }
        return host.rebuildAsync(forcePush)
    }

    private fun applyBatch(upserts: List<PackSource?>, removals: Set<String?>): Boolean {
        val ids = removals.filterNotNull().toSet()
        if (ids.size != removals.size || ids.any { it.isBlank() }) return false
        val next = linkedMapOf<String, PackSource>()
        for (source in upserts) {
            val id = source?.id()
            if (id.isNullOrBlank() || id in ids || id in next || source.file() == null) return false
            next[id] = source
        }
        registry.get().updateDynamic(next, ids)
        return true
    }

    override fun invalidate(id: String) {
        if (id in sourceIds()) host.rebuild(false)
    }

    override fun sourceIds(): Set<String> = registry.get().registered().keys

    override fun version(): Int = host.status().version()

    override fun url(): String = host.status().url()

    override fun sha1(): String = host.status().sha1()

    override fun rebuild(announce: Boolean) {
        host.rebuild(announce)
    }

    override fun rebuildAsync(announce: Boolean): CompletableFuture<BuildResult> = host.rebuildAsync(announce)

    override fun snapshot(): BuildResult = host.snapshot()

    override fun status(player: UUID?): PackStatus = if (player == null) PackStatus.UNKNOWN else host.status(player)

    override fun hashOf(player: UUID?): String? = if (player == null) null else host.hashOf(player)

    override fun lastError(): String? = host.lastError()

    override fun push(player: UUID?, force: Boolean): Int {
        if (player == null) {
            return 0
        }
        return host.push(player, force)
    }

    /** 重载配置后把注册过的来源重投进新注册表，返回重投数量。 */
    fun reapply(fresh: SourceRegistry): Int {
        val sources = registry.get().registered()
        fresh.updateDynamic(sources, emptySet())
        return sources.size
    }

    /** 把通过的来源转成合并器认的 DTO。 */
    fun toZip(source: PackSource): ZipSource = ZipSource(
        source.id(),
        source.enabled(),
        source.file(),
        source.sha1(),
        source.priority(),
        source.namespaces(),
        source.version()
    )
}
