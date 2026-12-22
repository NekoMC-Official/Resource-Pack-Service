package moe.nekomc.resourcepack.pack

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import moe.nekomc.resourcepack.api.BuildResult
import moe.nekomc.resourcepack.core.Hashing
import moe.nekomc.resourcepack.core.ZipSource
import moe.nekomc.resourcepack.delivery.FanoutController
import moe.nekomc.resourcepack.merge.MergeResult
import moe.nekomc.resourcepack.merge.Merger
import moe.nekomc.resourcepack.merge.MergeUnavailableException
import moe.nekomc.resourcepack.merge.Mergers

/**
 * 合成 + 落盘 + 下发。
 *
 * 构建放在异步线程（rps-pack 是外部进程，不能占主线程），结果以不可变快照对外，
 * 所以 /rps status 和推送永远读到一份自洽的 url/sha1/version。
 */
class PackPublisher(private val plugin: PackHost) {

    private class Round {
        var announce = false
        val waiters = mutableListOf<CompletableFuture<BuildResult>>()
    }

    private val channel = PackChannel.DEFAULT
    private val current = AtomicReference(PackSnapshot.empty())
    private val publicationLock = Any()
    private var running = false
    private var pending: Round? = null
    private var inFlight: Round? = null
    private val community = AtomicReference<List<ZipSource>>(emptyList())
    private val fanoutRef = AtomicReference<FanoutController?>(null)
    private val active = AtomicBoolean(true)
    private var lastFingerprint: String? = null
    private var cleaned = false

    fun snapshot(): PackSnapshot = current.get()

    fun isActive(): Boolean = active.get()

    fun buildResult(): BuildResult {
        val value = current.get()
        val empty = value.revision() > 0 && value.sha1().isEmpty()
        val ok = (empty || value.ready()) && value.error().isBlank()
        return BuildResult(ok, value.sha1(), value.version().toLong(), value.url(), value.entries(),
            value.bytes(), value.error(), value.revision(), empty, value.includedSources())
    }

    /** 社区包按插件绑定筛选后的来源；由插件入口在启动/重载/插件启停时刷新。 */
    fun setCommunitySources(sources: List<ZipSource>): Boolean {
        val next = sources.toList()
        if (sameSources(community.get(), next)) {
            return false
        }
        community.set(next)
        return true
    }

    fun sameSources(left: List<ZipSource>, right: List<ZipSource>): Boolean {
        if (left.size != right.size) {
            return false
        }
        return left.indices.all { index ->
            val a = left[index]
            val b = right[index]
            a.id() == b.id() && a.enabled() == b.enabled() && a.path() == b.path() &&
                a.sha1() == b.sha1() && a.priority() == b.priority() &&
                a.namespaces() == b.namespaces() && a.version() == b.version()
        }
    }

    fun communitySources(): List<ZipSource> = community.get()

    @Synchronized
    fun building(): Boolean = running

    fun rebuildAsync(announce: Boolean): CompletableFuture<BuildResult> =
        CompletableFuture<BuildResult>().also { request(announce, it) }

    fun rebuild(announce: Boolean) = request(announce, null)

    private fun request(announce: Boolean, waiter: CompletableFuture<BuildResult>?) {
        synchronized(this) {
            if (!active.get()) {
                waiter?.complete(BuildResult.unavailable("发布器已被替换"))
                return
            }
            val round = pending ?: Round().also { pending = it }
            round.announce = round.announce || announce
            if (waiter != null) round.waiters.add(waiter)
            if (running) return
            running = true
        }
        try {
            plugin.scheduler().runAsyncNow { drain() }
        } catch (error: Throwable) {
            val failed = synchronized(this) {
                running = false
                pending.also { pending = null }
            }
            val result = BuildResult.unavailable("无法排程合成：" + (error.message ?: error.javaClass.simpleName))
            failed?.waiters?.forEach { it.complete(result) }
            plugin.logger().warning(result.error())
        }
    }

    // 取走整轮请求与转为空闲必须在同一把锁下，完成回调可以安全地再请求下一轮。
    private fun drain() {
        while (true) {
            val round = synchronized(this) {
                val next = pending
                if (next == null) {
                    running = false
                    return
                }
                pending = null
                inFlight = next
                next
            }
            try {
                buildLock.withLock {
                    if (active.get()) build(round.announce)
                }
            } catch (error: Throwable) {
                val detail = error.message ?: error.javaClass.simpleName
                current.set(current.get().failed(detail))
                plugin.logger().severe("合成失败：" + detail)
            }
            val result = synchronized(this) {
                inFlight = null
                if (active.get()) buildResult() else BuildResult.unavailable("发布器已被替换")
            }
            round.waiters.forEach { it.complete(result) }
        }
    }

    fun supersede() {
        synchronized(publicationLock) { active.set(false) }
        val rounds = synchronized(this) {
            listOfNotNull(inFlight, pending).also { pending = null }
        }
        val failure = BuildResult.unavailable("发布器已被替换")
        rounds.forEach { round -> round.waiters.forEach { it.complete(failure) } }
        fanoutRef.getAndSet(null)?.close()
    }

    /**
     * 统一推送调度器；下发器未就绪时返回 null，调用方退回逐个推送。
     */
    fun fanout(): FanoutController? {
        if (!active.get()) {
            return null
        }
        val delivery = plugin.delivery() ?: return null
        fanoutRef.get()?.let { return it }
        synchronized(this) {
            if (!active.get()) return null
            fanoutRef.get()?.let { return it }
            val config = plugin.config()
            // 限速时一个包可能要下几十分钟，超时放宽到 1 小时，免得限速被当成下载失败。
            val pendingTimeout = if (config.deliveryHttpEgressKbps() > 0) 3_600_000L else 120_000L
            val created = FanoutController(
                delivery,
                plugin.scheduler(),
                plugin.logger(),
                config.deliveryFanoutMaxConcurrent(),
                config.deliveryFanoutJitterMs(),
                config.deliveryFanoutRetry(),
                config.deliveryFanoutRamp(),
                pendingTimeoutMs = pendingTimeout,
            )
            fanoutRef.set(created)
            return created
        }
    }

    /** 已存在的推送调度器；不创建。供退服等生命周期回调使用。 */
    fun fanoutOrNull(): FanoutController? = fanoutRef.get()

    /** 合并实现的名字，用于状态展示。 */
    fun engineLabel(): String = try {
        Mergers.label(merger())
    } catch (exception: MergeUnavailableException) {
        "未就绪"
    }

    /** 两版条目差异，第一条是汇总。 */
    @JvmOverloads
    fun diffReport(limit: Int = 20): List<String> = EntryManifest.report(plugin.config().outputDir(), limit)

    private fun build(announce: Boolean) {
        val config = plugin.config()
        val output = config.outputDir()
        Files.createDirectories(output)
        if (!cleaned) {
            cleanStaging(output)
            cleanStaging(plugin.dataFolder())
            cleaned = true
        }
        val sources = (plugin.registry().ordered() + community.get()).filter { it.enabled() }
        val temporary = mutableListOf<Path>()
        fun staging(prefix: String): Path =
            Files.createTempFile(output, prefix, ".staging.zip").also { temporary.add(it) }

        try {
            val fingerprint = SourceFingerprint.create().add(config.packFormat().toString()).add(config.description())
            val included = linkedMapOf<String, String>()
            val zips = sources.map { source ->
                val id = source.id()
                require(id !in included) { "来源 id 重复：$id" }
                val file = source.file().toRealPath()
                val copy = staging("source-")
                // 输入只读一遍，校验与合并使用同一份字节，即使调用方在构建期间替换文件。
                val digest = MessageDigest.getInstance("SHA-1")
                DigestInputStream(Files.newInputStream(file), digest).use {
                    Files.copy(it, copy, StandardCopyOption.REPLACE_EXISTING)
                }
                val actual = Hashing.hex(digest.digest())
                val declared = source.sha1()
                require(declared.isNullOrBlank() || actual.equals(declared, ignoreCase = true)) {
                    "来源 $id SHA-1 不匹配：声明 $declared，实际 $actual"
                }
                included[id] = actual
                val priority = source.priority()
                fingerprint.add(id).add(file.toString()).add(actual).add(priority.toString()).add(source.version())
                ZipSource(id, true, copy, actual, priority, source.namespaces(), source.version())
            }
            val key = fingerprint.hex()
            val previous = current.get()
            val target = output.resolve("merged.zip")
            if (key == lastFingerprint && previous.error().isBlank() &&
                (zips.isEmpty() || (Files.isRegularFile(target) &&
                    Files.isRegularFile(channel.file(output, previous.sha1()))))) return

            val created = if (zips.isEmpty()) null else staging("merged-")
            val result = created?.let { merger().merge(zips, config.packFormat(), config.description(), it) }
            result?.warnings()?.forEach { plugin.logger().warning(it) }
            if (result != null && result.bytes() > config.maxBytes()) {
                error("合成包 ${result.bytes()} 字节，超过 merge.max-bytes=${config.maxBytes()}")
            }
            val delivery = plugin.delivery() ?: error("下发器尚未就绪")
            val sha1 = result?.sha1().orEmpty()
            val url = if (result == null) "" else channel.url(delivery.baseUrl(), config.deliveryHttpPath(), sha1)
            if (result != null && url.isBlank()) error("没有可用的下载地址，请检查 delivery.http.public-url")
            val builtAt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.systemDefault()).format(Instant.now())
            val immutable = if (result != null) channel.file(output, sha1) else null
            val alias = created?.let {
                require(Hashing.sha1Hex(it) == sha1) { "合成包 SHA-1 校验失败" }
                staging("alias-").also { copy -> Files.copy(it, copy, StandardCopyOption.REPLACE_EXISTING) }
            }
            val state = plugin.stateStore()
            val changed = synchronized(publicationLock) {
                if (!active.get()) return
                if (created != null && immutable != null) {
                    Files.createDirectories(immutable.parent)
                    Files.move(created, immutable, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
                // 撤销优先封闭下载。磁盘异常时报告失败并允许重试，不能重新开放旧资源。
                if (alias == null) delivery.publish("", "")
                val changed = try {
                    if (alias == null) {
                        fanoutRef.getAndSet(null)?.close()
                        delivery.remove(channel.uuid())
                        Files.deleteIfExists(target)
                    }
                    state.commit(sha1, builtAt)
                } catch (error: Exception) {
                    if (alias == null) {
                        current.set(PackSnapshot("", "", previous.version(), 0L, 0, builtAt, "", "撤回未完成",
                            previous.revision(), emptyMap()))
                    }
                    throw IOException("写入发布状态失败：" + error.message, error)
                }
                if (alias != null) {
                    Files.move(alias, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    delivery.publish(url, sha1)
                }
                current.set(PackSnapshot(url, sha1, state.generation(), result?.bytes() ?: 0L,
                    result?.entries() ?: 0, builtAt, result?.summary() ?: "无有效来源", "", state.revision(), included))
                lastFingerprint = key
                changed
            }
            if (!active.get()) return
            try {
                if (result != null && changed && announce) {
                    announce(result)
                }
            } catch (exception: Exception) {
                plugin.logger().warning("推送通知失败：" + exception.message)
            }
            try {
                val directory = channel.directory(output)
                if (Files.isDirectory(directory)) {
                    Files.list(directory).use { files ->
                        files.filter { it != immutable && it.fileName.toString().matches(Regex("[0-9a-f]{40}\\.zip")) }
                            .forEach { discard(it) }
                    }
                }
                if (result != null && immutable != null) {
                    EntryManifest.rotateAndWrite(output, immutable)
                    ConflictReport.write(output, current.get(), result)
                }
            } catch (exception: Exception) {
                plugin.logger().warning("清理旧包或写入合成报告失败：" + exception.message)
            }
            plugin.logger().info("发布完成：第 ${state.generation()} 版 / ${sources.size} 个来源 / ${current.get().summary()}")
        } finally {
            temporary.forEach { discard(it) }
        }
    }

    private fun cleanStaging(dir: Path) {
        if (!Files.isDirectory(dir)) return
        Files.list(dir).use { files ->
            files.filter {
                Files.isRegularFile(it) && stagingName.matches(it.fileName.toString())
            }.forEach { discard(it) }
        }
    }

    private fun discard(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (error: IOException) {
            plugin.logger().warning("清理文件失败：$path：" + error.message)
        }
    }

    private fun announce(result: MergeResult) {
        val config = plugin.config()
        val delivery = plugin.delivery() ?: return
        when (config.pushMode().lowercase(Locale.ROOT)) {
            "none" -> return
            "force" -> {
                val targets = plugin.onlinePlayers().map { it.uniqueId() }
                val sha1 = result.sha1()
                val controller = fanout()
                if (controller != null) {
                    // force 不看客户端已加载状态；摘要仍传当前包，便于回执配对。
                    controller.enqueue(targets, result.sha1(), false, force = true)
                    plugin.logger().info("按 force 排队重推 " + targets.size + " 名玩家")
                } else {
                    var pushed = 0
                    for (id in targets) {
                        pushed += delivery.push(id, delivery.resolve(id, sha1), true)
                    }
                    plugin.logger().info("按 force 重推给 " + pushed + " 名玩家")
                }
            }
            else -> {
                val message = config.notifyMessage()
                for (player in plugin.onlinePlayers()) {
                    player.sendMessage(message)
                }
            }
        }
    }

    private fun merger(): Merger =
        Mergers.rust(plugin.config(), plugin.engineConfig(), plugin.dataFolder(), plugin.logger())

    companion object {

        // 只清理服务及合并器生成的文件，配置的输出目录可能与其他程序共享。
        private val stagingName = Regex(
            """state\.json\.tmp|conflicts-\d+\.tmp|\.merged-\d+\.staging\.zip\.\d+\.tmp|""" +
                """(?:merged|source|alias)(?:-\d+|\.zip)?\.(?:tmp|staging(?:\.zip(?:\.stderr)?)?)"""
        )

        /** 跨实例串行化构建：reload 会换发布器，但输出目录只有一份。 */
        private val buildLock = ReentrantLock()

        /** 给地址拼上版本参数；已有查询串时用 &。 */
        @JvmStatic
        fun withVersion(base: String?, version: Int): String {
            if (base.isNullOrBlank()) {
                return ""
            }
            val value = maxOf(version, 1)
            val separator = if (base.contains('?')) '&' else '?'
            return base + separator + "v=" + value
        }
    }
}
