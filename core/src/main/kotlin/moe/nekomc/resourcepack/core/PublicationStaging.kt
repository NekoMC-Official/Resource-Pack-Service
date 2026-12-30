package moe.nekomc.resourcepack.core

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** 临时文件与目标同一文件系统。只认本服务的命名，拒绝目录链接。 */
internal object PublicationStaging {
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

    fun clean(parent: Path) {
        Files.list(directory(parent)).use { files ->
            files.filter { owned.matches(it.fileName.toString()) && Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }
                .forEach { Files.deleteIfExists(it) }
        }
    }
}
