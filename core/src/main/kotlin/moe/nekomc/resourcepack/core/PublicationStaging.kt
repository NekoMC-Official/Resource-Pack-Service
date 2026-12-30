package moe.nekomc.resourcepack.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

/** 临时文件与目标同一文件系统。只认本服务的命名，拒绝目录链接。 */
internal object PublicationStaging {
    private val iconName = Regex("""rps-icon-[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\.tmp""")
    private val owned = Regex(
        """rps-(?:merged|source|alias|backup)-\d+\.staging\.zip(?:\.stderr)?|""" +
            """\.rps-merged-\d+\.staging\.zip\.\d+\.tmp|rps-(?:state|conflicts|icon)-\d+\.tmp"""
    )

    private fun directory(parent: Path): Path {
        val dir = parent.resolve(".rps-staging")
        Files.createDirectories(dir)
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) || dir.toRealPath().parent != parent.toRealPath()) {
            throw IOException("发布临时目录不可使用链接：$dir")
        }
        return dir
    }

    fun create(parent: Path, role: String, suffix: String = ".tmp"): Path =
        Files.createTempFile(directory(parent), "rps-$role-", suffix)

    /** 在合并器根目录直接排他创建，不经过可替换的子目录，也不重新打开文件。 */
    fun writeIcon(parent: Path, bytes: ByteArray, temporary: MutableList<Path>): Path {
        val path = parent.toRealPath().resolve("rps-icon-${UUID.randomUUID()}.tmp")
        Files.newOutputStream(path, StandardOpenOption.CREATE_NEW, LinkOption.NOFOLLOW_LINKS).use {
            temporary.add(path)
            it.write(bytes)
        }
        return path
    }

    fun clean(dataFolder: Path, parent: Path) {
        val output = parent.toAbsolutePath()
        if (output != output.normalize()) return
        // 输出目录可独立配置，位于数据目录外时从文件系统根开始检查。
        val base = if (output.startsWith(dataFolder)) dataFolder else output.root
        var dir = base.toRealPath()
        for (part in base.relativize(output.resolve(".rps-staging"))) {
            dir = dir.resolve(part)
            val attrs = try {
                Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: NoSuchFileException) {
                return
            }
            // Windows 目录联接可同时报告为目录和其他类型。
            if (!attrs.isDirectory || attrs.isOther || attrs.isSymbolicLink) return
        }
        sweep(dir) { owned.matches(it) || iconName.matches(it) }
    }

    fun cleanIconSnapshots(dataFolder: Path) = sweep(dataFolder.toRealPath(), iconName::matches)

    private fun sweep(dir: Path, matches: (String) -> Boolean) {
        Files.list(dir).use { files ->
            files.filter { matches(it.fileName.toString()) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .forEach { Files.deleteIfExists(it) }
        }
    }
}
