package moe.nekomc.resourcepack.pack

import java.io.IOException
import java.util.UUID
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
    val receipts: PackReceipts = previous?.takeIf { it.channel == channel }?.receipts ?: PackReceipts()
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

    internal fun services(): Map<String, RegisteredSources> = active.channels.mapValues { it.value.binding.service }
    fun service(): RegisteredSources = primary().binding.service
    fun primary() = active.channels.getValue("default")
    fun all(): Collection<ChannelRuntime> = java.util.Collections.unmodifiableCollection(active.channels.values)
    fun owns(uuid: UUID) = all().any { it.channel.uuid() == uuid }

    @Synchronized
    fun join(player: UUID, pop: Consumer<UUID>) {
        val view = active
        val stale = view.managed.toMutableSet()
        for (runtime in view.channels.values) {
            if (runtime.publisher.join(player)) stale.remove(runtime.channel.uuid())
        }
        stale.forEach(pop::accept)
    }

    @Synchronized
    fun reload(plan: ChannelPlan, engine: EngineConfig,
               factory: BiFunction<ChannelRuntime, PackHttpServer?, ChannelDelivery>, retire: Consumer<UUID>) {
        val old = active.channels
        val config = plan.active.getValue("default")
        val previous = old["default"]?.config()
        val server = if (!config.deliveryHttpEnabled()) null
            else if (previous != null && sameEndpoint(previous, config)) http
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
                if (rebind) http?.start()
                throw IllegalArgumentException("HTTP 出口启动失败：" + error.message, error)
            }
        }
        for ((id, runtime) in old) {
            if (runtime === next[id]) continue
            runtime.close()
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
        for (runtime in old.values) {
            if (!owns(runtime.channel.uuid())) retire.accept(runtime.channel.uuid())
        }
    }

    private fun sameEndpoint(a: RpsConfig, b: RpsConfig) =
        a.deliveryHttpEnabled() && a.deliveryHttpPort() == b.deliveryHttpPort() &&
        a.deliveryHttpBind() == b.deliveryHttpBind() && a.outputDir() == b.outputDir() &&
        a.deliveryHttpPath() == b.deliveryHttpPath() && a.deliveryHttpMaxConcurrent() == b.deliveryHttpMaxConcurrent() &&
        a.deliveryHttpEgressKbps() == b.deliveryHttpEgressKbps()

    fun rebuild() = all().forEach { it.publisher.rebuild(true) }

    @Synchronized
    override fun close() {
        all().forEach { it.close() }
        active = Active(emptyMap(), emptySet())
        http?.close()
        http = null
    }
}
