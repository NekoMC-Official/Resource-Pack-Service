package moe.nekomc.resourcepack.merge

import com.google.gson.JsonObject
import java.io.IOException
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** 合并器以工作目录为图标读取边界，不同目录不能共用同一个进程。 */
object RustPackServe {

    /** 失败后的冷却时长：期间直接走一次性进程，到点后允许重新尝试常驻会话。 */
    private const val RETRY_MILLIS = 60_000L

    private val sessions = ConcurrentHashMap<Pair<Path, Path>, Slot>()

    init {
        Runtime.getRuntime().addShutdownHook(Thread({
            closeAll()
        }, "rps-pack-serve-shutdown"))
    }

    /** 返回合并报告；会话不可用或处于冷却期时返回 null，调用方走一次性进程。 */
    @JvmStatic
    fun call(binary: Path, workDir: Path, frame: JsonObject, timeoutMs: Int): JsonObject? {
        val key = binary.toAbsolutePath().normalize() to workDir.toAbsolutePath().normalize()
        return sessions.computeIfAbsent(key) { Slot() }.call(frame, timeoutMs) {
            RustPackServeSession.start(key.first, key.second)
        }
    }

    /** 同一二进制的取用、换进程和冷却一起串行，避免并发请求误关刚重建的会话。 */
    internal class Slot {
        @Volatile
        var session: RustPackServeSession? = null
            private set
        private var retryAt = 0L
        private var closed = false

        @Synchronized
        fun close() {
            closed = true
            session?.close()
            session = null
        }

        @Synchronized
        fun call(frame: JsonObject, timeoutMs: Int, start: () -> RustPackServeSession): JsonObject? {
            if (closed || System.currentTimeMillis() < retryAt) return null
            val cached = session
            if (cached != null) {
                var disconnected = !cached.isAlive
                try {
                    if (!disconnected) return cached.call(frame, timeoutMs)
                } catch (_: IOException) {
                    // 只重放已断开的旧管道；超时、中断等不能当作空闲退出。
                    disconnected = !cached.isAlive
                }
                cached.close()
                session = null
                if (!disconnected) return null
            }

            return try {
                val fresh = start()
                session = fresh
                val result = fresh.call(frame, timeoutMs)
                retryAt = 0L
                result
            } catch (error: Exception) {
                val what = if (session == null) "启动常驻会话失败" else "常驻会话调用失败"
                session?.close()
                session = null
                if (retryAt == 0L) {
                    System.err.println("[资源包] $what，$RETRY_MILLIS ms 内改用一次性进程：${error.message}")
                }
                retryAt = System.currentTimeMillis() + RETRY_MILLIS
                null
            }
        }
    }

    /** 当前存活的常驻会话数，供测试确认复用而不是每次新建。 */
    @JvmStatic
    fun activeSessions(): Int = sessions.values.count { it.session?.isAlive == true }

    @JvmStatic
    fun close(binary: Path) {
        val path = binary.toAbsolutePath().normalize()
        sessions.forEach { (key, slot) ->
            if (key.first == path && sessions.remove(key, slot)) slot.close()
        }
    }

    private fun closeAll() {
        // JVM 退出时直接关闭管道，不等待在途请求超时。
        for (slot in sessions.values) slot.session?.close()
    }
}
