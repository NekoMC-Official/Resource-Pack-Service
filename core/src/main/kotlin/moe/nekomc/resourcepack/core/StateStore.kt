package moe.nekomc.resourcepack.core

import com.google.gson.JsonParser
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/** 持久化内容世代与每次发布的修订号。 */
class StateStore(private val file: Path) {

    private var revisionValue = 0L
    private var generationValue: Int = 0
    private var sha1Value: String = ""
    private var builtAtValue: String = ""

    init {
        load()
    }

    @Synchronized
    fun revision(): Long = revisionValue

    @Synchronized
    fun generation(): Int = generationValue

    @Synchronized
    fun lastSha1(): String = sha1Value

    @Synchronized
    fun lastBuildAt(): String = builtAtValue

    /**
     * 提交一次构建结果。
     *
     * @return true 表示内容确实变了（世代号已加一）；false 表示同一份内容，世代号不变
     */
    @Synchronized
    fun commit(sha1: String, buildAt: String): Boolean {
        val changed = generationValue == 0 || !sha1Value.equals(sha1, ignoreCase = true)
        val generation = if (changed) Math.incrementExact(generationValue) else generationValue
        val revision = Math.incrementExact(revisionValue)
        val text = "{\"generation\":$generation,\"revision\":$revision,\"sha1\":\"$sha1\",\"builtAt\":\"$buildAt\"}\n"
        val temp = PublicationStaging.create(file.toAbsolutePath().parent, "state")
        try {
            Files.writeString(temp, text, StandardCharsets.UTF_8)
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (unsupported: AtomicMoveNotSupportedException) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temp)
        }
        revisionValue = revision
        generationValue = generation
        sha1Value = sha1
        builtAtValue = buildAt
        return changed
    }

    private fun load() {
        if (Files.notExists(file)) return
        try {
            val saved = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).asJsonObject
            val generation = saved.get("generation").asString.toInt()
            val revision = saved.get("revision")?.asString?.toLong() ?: generation.toLong()
            val sha1 = saved.get("sha1").asString
            val builtAt = saved.get("builtAt").asString
            require(generation >= 0 && revision >= generation) { "世代或修订号无效" }
            generationValue = generation
            revisionValue = revision
            sha1Value = sha1
            builtAtValue = builtAt
        } catch (error: Exception) {
            Logger.getLogger(StateStore::class.java.name).warning(
                "读取发布状态失败，将从零开始：$file (" + (error.message ?: error.javaClass.name) + ")"
            )
        }
    }
}
