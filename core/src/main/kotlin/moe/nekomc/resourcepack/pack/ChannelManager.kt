package moe.nekomc.resourcepack.pack

import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import java.util.function.BiFunction
import java.util.function.Consumer
import moe.nekomc.resourcepack.api.PackStatus
import moe.nekomc.resourcepack.config.ChannelPlan
import moe.nekomc.resourcepack.config.RpsConfig
import moe.nekomc.resourcepack.core.EngineConfig
import moe.nekomc.resourcepack.core.SourceRegistry
import moe.nekomc.resourcepack.core.StateStore
import moe.nekomc.resourcepack.delivery.ChannelDelivery
import moe.nekomc.resourcepack.delivery.PackHttpServer
import moe.nekomc.resourcepack.delivery.PackReceipts
import moe.nekomc.resourcepack.delivery.WatermarkService
import moe.nekomc.resourcepack.platform.Scheduler
import moe.nekomc.resourcepack.watch.SourceWatcher

/** 同名通道重载保留外部句柄和动态来源。只有相同 UUID 可以续用在途回执。 */
class ChannelRuntime internal constructor(
    platform: PackHost,
    private val settings: RpsConfig,
    private val engine: EngineConfig,
    previous: ChannelRuntime?,
    manager: ChannelManager
) : PackHost by platform, AutoCloseable {
    val channel = settings.channel
    val receipts = manager.receipts(channel.uuid())
    private val sources: SourceRegistry = previous?.registry() ?: SourceRegistry()
    val folder = if (channel.id() == "default") platform.dataFolder()
        else platform.dataFolder().resolve("channels").resolve(channel.id())
    private val state: StateStore = previous?.stateStore() ?: StateStore(folder.resolve("state.json"))
    internal val binding: Binding = previous?.binding ?: Binding(sources, manager)
    val publisher = PackPublisher(this)
    internal lateinit var transport: ChannelDelivery
    private val watcher = SourceWatcher(this, settings.watchSeconds(), {
        (sources.all() + publisher.communitySources()).mapNotNull { it.file() }
    }) { publisher.rebuild(true) }

    override fun registry() = sources
    override fun config() = settings
    override fun engineConfig() = engine
    override fun stateStore() = state
    override fun delivery() = transport

    internal fun activate() {
        sources.replaceConfig(settings.sources())
        binding.current = this
        if (settings.watchEnabled()) {
            try {
                watcher.start()
            } catch (error: RuntimeException) {
                logger().warning("通道 ${channel.id()} 侦测启动失败：" + error.message)
            }
        }
    }

    override fun close() {
        publisher.supersede()
        watcher.stop()
        transport.close()
    }

    internal class Binding(sources: SourceRegistry, manager: ChannelManager) : Host {
        @Volatile lateinit var current: ChannelRuntime
        val service = RegisteredSources({ sources }, this, { current.channel }, { manager.services() })
        override fun active() = current.publisher.isActive()
        override fun rebuild(announce: Boolean) = current.publisher.rebuild(announce)
        override fun rebuildAsync(announce: Boolean) = current.publisher.rebuildAsync(announce)
        override fun snapshot() = current.publisher.buildResult()
        override fun lastError() = snapshot().error()
        override fun status() = if (!active()) HostStatus.empty() else current.publisher.snapshot().let { HostStatus(it.version(), it.url(), it.sha1()) }
        override fun status(player: UUID): PackStatus = current.delivery().status(player)
        override fun hashOf(player: UUID): String? = current.delivery().loadedSha1(player)
        override fun push(player: UUID, force: Boolean) = current.delivery().push(player, force)
    }
}

/** 两个平台共用同一份通道表，进服只对受托管的 UUID 做差集。 */
class ChannelManager(private val platform: PackHost) : AutoCloseable {
    private class Active(val channels: Map<String, ChannelRuntime>, val managed: Set<UUID>)
    @Volatile private var active = Active(emptyMap(), emptySet())
    private var http: PackHttpServer? = null
    inner class Join internal constructor(
        internal val player: UUID, internal val readyAt: Long, internal val stale: Set<UUID>,
        internal val pop: Consumer<UUID>, internal val schedule: Consumer<Join>
    ) : Runnable {
        internal var scheduled = false
        override fun run() = dispatch(this)
        fun cancel() = synchronized(this@ChannelManager) {
            if (joins[player] === this) quit(player)
        }
    }
    private val joins = linkedMapOf<UUID, Join>()
    private var ticker: Scheduler.Cancellable? = null

    internal fun services(): Map<String, RegisteredSources> = active.channels.mapValues { it.value.binding.service }
    fun service(): RegisteredSources = primary().binding.service
    fun primaryOrNull() = active.channels["default"]
    fun primary() = checkNotNull(primaryOrNull()) { "资源包服务尚未就绪" }
    fun all(): Collection<ChannelRuntime> = java.util.Collections.unmodifiableCollection(active.channels.values)
    // 协议只标识 UUID，即使通道下线或改名，旧连接仍可能返回终态。
    private val receiptsByUuid = ConcurrentHashMap<UUID, PackReceipts>()
    internal fun receipts(uuid: UUID) = receiptsByUuid.computeIfAbsent(uuid) { PackReceipts() }

    @Synchronized
    fun quit(player: UUID) {
        joins.remove(player)
        receiptsByUuid.values.forEach { it.quit(player) }
        active.channels.values.forEach { it.publisher.playerLeft(player) }
    }

    fun receiveRetired(uuid: UUID, player: UUID, connection: Any, status: PackStatus?) {
        if (all().none { it.channel.uuid() == uuid }) {
            receiptsByUuid[uuid]?.receive(player, connection, null, status)
        }
    }

    fun withdrawRetired(uuid: UUID, player: UUID, connection: Any, route: PackReceipts.Route) {
        val receipts = receiptsByUuid[uuid] ?: return
        // 实体线程执行时，新归属可能已排队或发出替换请求，不能再覆盖它。
        val owner = all().find { it.channel.uuid() == uuid }
        if (owner != null && receipts.sent(player, connection, owner.delivery().current())) return
        receipts.withdraw(player, connection, route)
    }

    @Synchronized
    fun join(player: UUID, pop: Consumer<UUID>, schedule: Consumer<Join>) {
        val view = active
        if (player in joins) return
        val batch = view.channels.values.any { it.publisher.snapshot().ready() }
        if (batch && ticker == null) ticker = platform.scheduler().runAsyncTimer(50, 50, ::tickJoins)
        val stale = view.managed.toMutableSet()
        for (runtime in view.channels.values) {
            if (runtime.publisher.join(player, batch)) stale.remove(runtime.channel.uuid())
        }
        if (!batch) return stale.forEach(pop::accept)
        val delay = ThreadLocalRandom.current().nextLong(primary().config().deliveryFanoutJitterMs() + 1L)
        joins[player] = Join(player, System.currentTimeMillis() + delay, stale, pop, schedule)
    }

    @Synchronized
    private fun tickJoins() {
        val now = System.currentTimeMillis()
        // 已交给玩家线程的批次也占用窗口，不能在慢 tick 时重复派发。
        val slots = minOf(200, (primaryOrNull()?.config()?.deliveryFanoutMaxConcurrent() ?: return) -
            joins.values.count { it.scheduled })
        for (runtime in active.channels.values) {
            runtime.publisher.fanoutOrNull()?.maintainJoins(now)
        }
        if (slots <= 0) return
        for (batch in joins.values.asSequence().filter { !it.scheduled && it.readyAt <= now }.take(slots).toList()) {
            if (!reserve(batch)) break
            try {
                batch.schedule.accept(batch)
            } catch (error: RuntimeException) {
                batch.cancel()
                platform.logger().warning("进服推送排程失败：" + error.message)
            }
        }
    }

    private fun reserve(batch: Join): Boolean {
        for (runtime in active.channels.values) {
            val publisher = runtime.publisher
            if (publisher.snapshot().ready() && publisher.fanout()?.reserveJoin(batch.player) == false) {
                for (channel in active.channels.values) channel.publisher.fanoutOrNull()?.releaseJoin(batch.player)
                batch.scheduled = false
                return false
            }
        }
        batch.scheduled = true
        return true
    }

    @Synchronized
    private fun dispatch(batch: Join) {
        val player = batch.player
        // 重载或换版可能已替换窗口，必须在撤包前重新确认整批都可发送。
        if (joins[player] !== batch || !reserve(batch)) return
        joins.remove(player)
        val view = active
        val stale = view.managed.toMutableSet()
        for (runtime in view.channels.values) {
            val uuid = runtime.channel.uuid()
            if (uuid !in batch.stale && runtime.publisher.snapshot().ready()) stale.remove(uuid)
        }
        for (uuid in stale) try {
            batch.pop.accept(uuid)
        } catch (error: RuntimeException) {
            platform.logger().warning("撤包失败：" + error.message)
        }
        for (runtime in view.channels.values) try {
            runtime.publisher.dispatchJoin(player, runtime.delivery())
        } catch (error: RuntimeException) {
            platform.logger().warning("通道 ${runtime.channel.id()} 进服推送失败：" + error.message)
        }
    }

    @Synchronized
    fun reload(plan: ChannelPlan, engine: EngineConfig,
               factory: BiFunction<ChannelRuntime, PackHttpServer?, ChannelDelivery>, retire: Consumer<UUID>) {
        val old = active.channels
        val config = plan.active.getValue("default")
        val previous = old["default"]?.config()
        val server = if (!config.deliveryHttpEnabled()) null
            else if (previous != null && http?.running() == true && sameEndpoint(previous, config)) http
            else PackHttpServer(config.outputDir().resolve("merged.zip"), config.deliveryHttpBind(),
                config.deliveryHttpPort(), config.deliveryHttpPath(), config.deliveryHttpMaxConcurrent(),
                config.deliveryHttpEgressKbps() * 1024L, config.serveBeforeReady())
        val next = plan.active.mapValues { (id, settings) ->
            val current = old[id]
            if (current != null && current.config() == settings && current.engineConfig() == engine && server === http) current
            else ChannelRuntime(platform, settings, engine, current, this).also {
                it.transport = factory.apply(it, server)
                it.transport.setWatermark(WatermarkService(it.folder, settings.deliveryWatermarkMode(),
                    settings.deliveryWatermarkSecret(), settings.deliveryWatermarkLedgerBytes(), platform.logger()))
            }
        }
        if (server != null && server !== http) {
            val rebind = http?.port() == config.deliveryHttpPort()
            if (rebind) http?.close()
            try {
                server.start()
            } catch (error: IOException) {
                if (rebind) try {
                    http?.start()
                } catch (restore: IOException) {
                    error.addSuppressed(restore)
                    throw IllegalArgumentException("HTTP 出口启动失败：${error.message}，旧出口恢复失败：${restore.message}", error)
                }
                throw IllegalArgumentException("HTTP 出口启动失败：" + error.message, error)
            }
        }
        val successors = next.values.associateBy { it.channel.uuid() }
        for ((id, runtime) in old) {
            if (runtime === next[id]) continue
            runtime.close()
            successors[runtime.channel.uuid()]?.publisher?.inheritEarlyJoins(runtime.publisher)
            http?.retire(id)
        }
        if (http !== server) http?.close()
        http = server
        for ((id, runtime) in next) {
            if (runtime === old[id]) continue
            server?.setWatermark(runtime.channel, runtime.delivery().watermark(), config.deliveryHttpVariantPath())
            runtime.activate()
        }
        active = Active(next, plan.managed)
        for ((id, runtime) in old) {
            if (runtime.channel == next[id]?.channel) continue
            try {
                retire.accept(runtime.channel.uuid())
            } catch (error: RuntimeException) {
                platform.logger().warning("通道 $id 已下线，撤包失败：" + error.message)
            }
        }
    }

    private fun sameEndpoint(a: RpsConfig, b: RpsConfig) =
        a.deliveryHttpEnabled() && a.deliveryHttpPort() == b.deliveryHttpPort() &&
        a.deliveryHttpBind() == b.deliveryHttpBind() && a.outputDir() == b.outputDir() &&
        a.deliveryHttpPath() == b.deliveryHttpPath() && a.deliveryHttpMaxConcurrent() == b.deliveryHttpMaxConcurrent() &&
        a.deliveryHttpEgressKbps() == b.deliveryHttpEgressKbps() && a.serveBeforeReady() == b.serveBeforeReady()

    fun rebuild() = all().forEach { it.publisher.rebuild(true) }

    @Synchronized
    override fun close() {
        ticker?.cancel()
        ticker = null
        joins.clear()
        all().forEach { it.close() }
        active = Active(emptyMap(), emptySet())
        receiptsByUuid.clear()
        http?.close()
        http = null
    }
}
