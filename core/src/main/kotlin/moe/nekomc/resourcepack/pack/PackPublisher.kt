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
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import moe.nekomc.resourcepack.api.BuildResult
import moe.nekomc.resourcepack.config.RpsConfig
import moe.nekomc.resourcepack.core.Hashing
import moe.nekomc.resourcepack.core.PublicationStaging
import moe.nekomc.resourcepack.core.ZipSource
import moe.nekomc.resourcepack.delivery.ChannelDelivery
import moe.nekomc.resourcepack.delivery.FanoutController
import moe.nekomc.resourcepack.merge.MergeResult
import moe.nekomc.resourcepack.merge.RustPackMerger
import moe.nekomc.resourcepack.merge.MergeUnavailableException
import moe.nekomc.resourcepack.merge.Mergers

/**
 * 合成 + 落盘 + 下发。
 *
 * 构建放在异步线程（rps-pack 是外部进程，不能占主线程），结果以不可变快照对外，
 * 所以 /rps status 和推送永远读到一份自洽的 url/sha1/version。
 */
class PackPublisher(private val plugin: PackHost) {

    private data class Publication(val snapshot: PackSnapshot, val ok: Boolean)

    private class Round {
        var announce = false
        val waiters = mutableListOf<CompletableFuture<BuildResult>>()

        fun finish(result: BuildResult) {
            // complete 会内联执行调用方回调，回调可能同步等待下一轮。
            for (waiter in waiters) Thread.startVirtualThread { waiter.complete(result) }
        }
    }

    private val channel by lazy { plugin.config().channel }
    private fun reportDir(output: Path) = if (channel.id() == "default") output else channel.directory(output)
    private fun unavailable(message: String) =
        BuildResult(false, "", 0, "", 0, 0, message, 0, false, emptyMap(), channel.id(), channel.uuid())
    private val current = AtomicReference(Publication(PackSnapshot.empty(), false))
    private val roundLock = Any()
    private val publicationLock = Any()
    private val earlyJoins = mutableSetOf<UUID>()
    private val batched = ConcurrentHashMap.newKeySet<UUID>()
    private var running = false
    private var pending: Round? = null
    private var inFlight: Round? = null
    private val community = AtomicReference<List<ZipSource>>(emptyList())
    private val fanoutRef = AtomicReference<FanoutController?>(null)
    private val active = AtomicBoolean(true)
    private var lastFingerprint: String? = null
    private var cleaned = false

    fun snapshot(): PackSnapshot = current.get().snapshot

    fun isActive(): Boolean = active.get()

    fun buildResult(): BuildResult {
        if (!active.get()) return unavailable("发布器已被替换")
        val (value, ok) = current.get()
        val empty = value.revision() > 0 && value.sha1().isEmpty()
        return BuildResult(ok, value.sha1(), value.version().toLong(), value.url(), value.entries(),
            value.bytes(), value.error(), value.revision(), empty, value.includedSources(), channel.id(), channel.uuid())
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

    /** 批次等待期间，首建和 force 广播均由本次进服覆盖。 */
    internal fun join(player: UUID, batch: Boolean): Boolean = synchronized(earlyJoins) {
        val snapshot = snapshot()
        if (!active.get()) return false
        if (batch && (snapshot.ready() || snapshot.revision() == 0L)) batched.add(player)
        if (snapshot.ready()) {
            val controller = fanout()
            if (!batch) controller?.enqueue(listOf(player), snapshot.sha1(), true)
            return true
        }
        // 等待首建补推不代表本服已有可用包，受管 UUID 仍须先撤回。
        if (snapshot.revision() == 0L) earlyJoins.add(player)
        false
    }

    internal fun dispatchJoin(player: UUID, delivery: ChannelDelivery) {
        synchronized(publicationLock) {
            if (player !in batched) return
            try {
                if (active.get() && snapshot().ready()) fanout()?.pushJoin(player, delivery)
            } finally {
                batched.remove(player)
                fanoutOrNull()?.releaseJoin(player)
            }
        }
    }

    /** 旧发布器已停用，新发布器尚未激活，进退服与重载由通道管理器串行处理。 */
    internal fun inheritEarlyJoins(previous: PackPublisher) {
        synchronized(previous.earlyJoins) {
            synchronized(earlyJoins) {
                earlyJoins.addAll(previous.earlyJoins)
                earlyJoins.addAll(previous.batched)
                batched.addAll(previous.batched)
                previous.batched.clear()
                previous.earlyJoins.clear()
            }
        }
    }

    fun playerLeft(player: UUID) {
        synchronized(earlyJoins) {
            earlyJoins.remove(player)
            batched.remove(player)
            fanoutOrNull()?.playerLeft(player)
        }
    }

    fun building(): Boolean = synchronized(roundLock) { running }

    fun rebuildAsync(announce: Boolean): CompletableFuture<BuildResult> =
        CompletableFuture<BuildResult>().also { request(announce, it) }

    fun rebuild(announce: Boolean) = request(announce, null)

    private fun request(announce: Boolean, waiter: CompletableFuture<BuildResult>?) {
        synchronized(roundLock) {
            if (!active.get()) {
                waiter?.complete(unavailable("发布器已被替换"))
                return
            }
            val round = pending ?: Round().also { pending = it }
            round.announce = round.announce || announce
            if (waiter != null) round.waiters.add(waiter)
            if (running) return
            running = true
        }
        schedule()
    }

    private fun schedule() {
        try {
            plugin.scheduler().runAsyncNow { drain() }
        } catch (error: Throwable) {
            val failed = synchronized(roundLock) {
                running = false
                pending.also { pending = null }
            }
            val result = unavailable("无法排程合成：" + detail(error))
            failed?.finish(result)
            plugin.logger().warning(result.error())
        }
    }

    private fun detail(error: Throwable) =
        error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.name

    private fun drain() {
        try {
            while (true) {
                val round = synchronized(roundLock) {
                    val next = pending ?: return
                    pending = null
                    inFlight = next
                    next
                }
                try {
                    buildLock.withLock {
                        if (active.get()) build(round.announce)
                    }
                } catch (error: Throwable) {
                    val message = detail(error)
                    current.set(Publication(snapshot().failed(message), false))
                    plugin.logger().severe("合成失败：" + message)
                }
                val result = synchronized(roundLock) {
                    if (inFlight == null) return
                    val result = if (active.get()) buildResult() else unavailable("发布器已被替换")
                    inFlight = null
                    result
                }
                round.finish(result)
            }
        } finally {
            // 退出与新请求可能交错，交接时必须重新检查 pending。
            val (aborted, restart) = synchronized(roundLock) {
                val aborted = inFlight
                inFlight = null
                running = active.get() && pending != null
                aborted to running
            }
            aborted?.finish(unavailable("合成意外终止"))
            if (restart) schedule()
        }
    }

    fun supersede() {
        synchronized(publicationLock) {
            synchronized(earlyJoins) {
                active.set(false)
                fanoutRef.getAndSet(null)?.let { earlyJoins.addAll(it.closeAndDrainPendingJoins()) }
            }
        }
        val rounds = synchronized(roundLock) {
            listOfNotNull(inFlight, pending).also {
                inFlight = null
                pending = null
                running = false
            }
        }
        val failure = unavailable("发布器已被替换")
        rounds.forEach { it.finish(failure) }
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
        synchronized(earlyJoins) {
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
            created.batched = batched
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
    fun diffReport(limit: Int = 20): List<String> = EntryManifest.report(reportDir(plugin.config().outputDir()), limit)

    private data class Icon(val file: Path, val sha1: String)

    private fun snapshotIcon(config: RpsConfig, merger: RustPackMerger,
                             fingerprint: SourceFingerprint, temporary: MutableList<Path>): Icon? {
        val name = config.packIcon()
        fingerprint.add("pack-icon").add(name)
        try {
            val path = Path.of(name)
            require(path.none { it.toString() == ".." }) { "路径不能包含 .." }
            val root = config.serverRoot.toRealPath()
            val relative = when {
                !path.isAbsolute -> path
                path.startsWith(config.serverRoot) -> config.serverRoot.relativize(path)
                path.startsWith(root) -> root.relativize(path)
                else -> throw IllegalArgumentException("路径超出服务端根目录")
            }
            require(relative.toString().isNotEmpty()) { "缺少图标文件名" }
            val bytes = merger.readIcon(root, relative)
            val sha1 = Hashing.sha1Hex(bytes)
            val copy = PublicationStaging.writeIcon(plugin.dataFolder(), bytes, temporary)
            fingerprint.add(root.resolve(relative).toString()).add(sha1)
            return Icon(copy, sha1)
        } catch (error: MergeUnavailableException) {
            throw error
        } catch (error: Exception) {
            plugin.logger().warning("通道 ${channel.id()} 跳过 pack-icon 覆写 $name：" + detail(error))
            return null
        }
    }

    private fun build(announce: Boolean) {
        val config = plugin.config()
        val output = config.outputDir()
        Files.createDirectories(output)
        if (!cleaned) {
            val dataFolder = plugin.dataFolder()
            PublicationStaging.clean(dataFolder, output)
            if (plugin is ChannelRuntime && channel.id() != "default") {
                PublicationStaging.clean(dataFolder, plugin.folder)
                PublicationStaging.clean(dataFolder, reportDir(output))
            } else if (!Files.isSameFile(dataFolder, output)) {
                // 数据目录兼作共享输出时，根目录中的同名文件可能是已登记的来源。
                PublicationStaging.clean(dataFolder, dataFolder)
                PublicationStaging.cleanIconSnapshots(dataFolder)
            }
            cleaned = true
        }
        val sources = (plugin.registry().ordered() + community.get()).filter { it.enabled() }
        val temporary = mutableListOf<Path>()
        fun staging(prefix: String): Path =
            PublicationStaging.create(output, prefix, ".staging.zip").also { temporary.add(it) }

        try {
            val fingerprint = SourceFingerprint.create().add(config.packFormat().toString()).add(config.description())
            val engine by lazy { merger() }
            val icon = if (config.packIcon().isEmpty() || sources.isEmpty()) null
                else snapshotIcon(config, engine, fingerprint, temporary)
            val included = linkedMapOf<String, String>()
            val zips = sources.map { source ->
                val id = source.id()
                require(id !in included) { "来源 id 重复：$id" }
                val file = source.file().toRealPath()
                val copy = staging("source")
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
            val (previous, success) = current.get()
            val target = reportDir(output).resolve("merged.zip")
            if (key == lastFingerprint && success &&
                (zips.isEmpty() || (Files.isRegularFile(target) &&
                    Files.isRegularFile(channel.file(output, previous.sha1()))))) {
                cleanRetired(output, previous.sha1())
                return
            }

            val created = if (zips.isEmpty()) null else staging("merged")
            val result = created?.let {
                engine.merge(zips, config.packFormat(), config.description(), it, icon?.file, icon?.sha1)
            }
            result?.warnings()?.forEach { warning ->
                plugin.logger().warning(if (icon == null) warning
                    else warning.replace(icon.file.toAbsolutePath().toString(), "(${channel.id()}) ${config.packIcon()}"))
            }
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
                staging("alias").also { copy -> Files.copy(it, copy, StandardCopyOption.REPLACE_EXISTING) }
            }
            val state = plugin.stateStore()
            val changed = synchronized(publicationLock) {
                if (!active.get()) return
                if (created != null && immutable != null) {
                    Files.createDirectories(immutable.parent)
                    Files.move(created, immutable, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                }
                val changed = if (alias == null) {
                    // 撤销后即使状态写盘失败也不能重新开放旧资源。
                    delivery.publish("", "")
                    fanoutRef.getAndSet(null)?.close()
                    try {
                        delivery.remove(channel.uuid())
                        Files.deleteIfExists(target)
                        commit(sha1, builtAt)
                    } catch (error: Exception) {
                        current.set(Publication(PackSnapshot("", "", previous.version(), 0L, 0, builtAt,
                            "", detail(error), previous.revision(), emptyMap()), false))
                        throw error
                    }
                } else {
                    val backup = if (Files.isRegularFile(target)) staging("backup").also {
                        Files.copy(target, it, StandardCopyOption.REPLACE_EXISTING)
                    } else null
                    val activate = delivery.prepare(url, sha1)
                    Files.move(alias, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    val committed = try {
                        commit(sha1, builtAt)
                    } catch (error: Throwable) {
                        try {
                            if (backup == null) Files.deleteIfExists(target)
                            else Files.move(backup, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        } catch (rollback: Exception) {
                            plugin.logger().severe("恢复合成包别名失败：" + detail(rollback))
                        }
                        throw error
                    }
                    activate.run()
                    committed
                }
                // 旧摘要已下线，旧队列的下载窗口不能阻塞新包，也不能再重试旧地址。
                if (result != null && previous.ready() && sha1 != previous.sha1()) fanoutRef.getAndSet(null)?.close()
                current.set(Publication(PackSnapshot(url, sha1, state.generation(), result?.bytes() ?: 0L,
                    result?.entries() ?: 0, builtAt, result?.summary() ?: "无有效来源", "", state.revision(), included), true))
                lastFingerprint = if (result?.iconStatus() == MergeResult.IconStatus.IO_ERROR) null else key
                changed
            }
            try {
                synchronized(earlyJoins) {
                    if (!active.get()) return
                    if (result != null && earlyJoins.isNotEmpty()) fanout()?.enqueue(earlyJoins.toList(), sha1, true)
                    earlyJoins.clear()
                }
                if (result != null && changed && announce) {
                    announce(result)
                }
            } catch (exception: Exception) {
                plugin.logger().warning("推送通知失败：" + exception.message)
            }
            cleanRetired(output, sha1)
            try {
                if (result != null && immutable != null) {
                    EntryManifest.rotateAndWrite(reportDir(output), immutable)
                    ConflictReport.write(reportDir(output), snapshot(), result)
                }
            } catch (exception: Exception) {
                plugin.logger().warning("写入合成报告失败：" + exception.message)
            }
            plugin.logger().info("发布完成：第 ${state.generation()} 版 / ${sources.size} 个来源 / ${snapshot().summary()}")
        } finally {
            temporary.forEach { discard(it) }
        }
    }

    private fun commit(sha1: String, builtAt: String): Boolean = try {
        plugin.stateStore().commit(sha1, builtAt)
    } catch (error: IOException) {
        throw IOException("写入发布状态失败：" + detail(error), error)
    }

    private fun cleanRetired(output: Path, sha1: String) {
        val directory = channel.directory(output)
        if (!Files.isDirectory(directory)) return
        try {
            Files.list(directory).use { files ->
                files.filter { it.fileName.toString() != "$sha1.zip" && retiredName.matches(it.fileName.toString()) }
                    .forEach { discard(it, retired = true) }
            }
        } catch (error: Exception) {
            plugin.logger().warning("列出旧资源包失败：" + detail(error))
        }
    }

    private fun discard(path: Path, retired: Boolean = false) {
        try {
            Files.deleteIfExists(path)
        } catch (error: IOException) {
            if (retired) plugin.logger().fine("旧资源包暂时无法删除，下轮重试：$path")
            else plugin.logger().warning("清理文件失败：$path：" + detail(error))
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
                val message = if (channel.id() == "default") config.notifyMessage()
                    else config.notifyMessage().replace("/rps push'", "/rps push @${channel.id()}'")
                for (player in plugin.onlinePlayers()) {
                    player.sendMessage(message)
                }
            }
        }
    }

    private fun merger(): RustPackMerger =
        Mergers.rustMerger(plugin.config(), plugin.engineConfig(), plugin.dataFolder(), plugin.logger())

    companion object {

        private val retiredName = Regex("""[0-9a-f]{40}\.zip""")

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
