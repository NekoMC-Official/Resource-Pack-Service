package moe.nekomc.resourcepack.core

import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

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
        file.parent?.let { Files.createDirectories(it) }
        val temp = file.resolveSibling(file.fileName.toString() + ".tmp")
        Files.writeString(temp, text, StandardCharsets.UTF_8)
        try {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (unsupported: AtomicMoveNotSupportedException) {
            Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
        }
        revisionValue = revision
        generationValue = generation
        sha1Value = sha1
        builtAtValue = buildAt
        return changed
    }

    private fun load() {
        if (Files.notExists(file)) return
        val text = Files.readString(file, StandardCharsets.UTF_8)
        generationValue = match(text, "generation")?.toIntOrNull() ?: 0
        revisionValue = match(text, "revision")?.toLongOrNull() ?: generationValue.toLong()
        sha1Value = match(text, "sha1").orEmpty()
        builtAtValue = match(text, "builtAt").orEmpty()
    }

    private fun match(text: String, key: String): String? {
        // 值里可能有空格（builtAt 的日期时间），不能用空白做分隔。
        val pattern = Regex("\"" + key + "\"\\s*:\\s*\"?([^\",}]*)")
        return pattern.find(text)?.groupValues?.get(1)
    }
}
