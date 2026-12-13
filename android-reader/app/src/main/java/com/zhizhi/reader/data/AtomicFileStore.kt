package com.zhizhi.reader.data

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object AtomicFileStore {
    private val SAFE_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,79}$")

    fun isSafeId(id: String): Boolean =
        SAFE_ID_REGEX.matches(id) && !id.contains("..")

    fun resolveSafeChild(rootDir: File, childName: String): File {
        require(isSafeId(childName)) { "Unsafe identifier: $childName" }
        val canonicalRoot = rootDir.canonicalFile
        val target = File(canonicalRoot, childName).canonicalFile
        val rootPath = canonicalRoot.toPath()
        val targetPath = target.toPath()
        require(targetPath.startsWith(rootPath) && targetPath != rootPath) {
            "Path escapes root directory: $childName"
        }
        return target
    }

    @Throws(IOException::class)
    fun writeUtf8Atomic(targetFile: File, content: String) {
        writeBytesAtomic(targetFile, content.toByteArray(StandardCharsets.UTF_8))
    }

    @Throws(IOException::class)
    fun writeBytesAtomic(targetFile: File, bytes: ByteArray) {
        val parent = targetFile.parentFile
            ?: throw IOException("Target file has no parent: ${targetFile.path}")
        if (!parent.exists() && !parent.mkdirs() && !parent.exists()) {
            throw IOException("Failed to create directory: ${parent.path}")
        }
        val tmpFile = File(parent, ".${targetFile.name}.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmpFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            moveAtomically(tmpFile, targetFile)
        } catch (t: Throwable) {
            runCatching { tmpFile.delete() }
            if (t is IOException) throw t
            throw IOException("Atomic write failed for ${targetFile.name}: ${t.message}", t)
        }
    }

    @Throws(IOException::class)
    fun moveAtomically(sourceFile: File, targetFile: File) {
        try {
            Files.move(
                sourceFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                sourceFile.toPath(),
                targetFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    @Throws(IOException::class)
    fun readUtf8IfExists(file: File): String? {
        if (!file.exists()) return null
        if (!file.isFile) throw IOException("Not a regular file: ${file.name}")
        return file.readText(StandardCharsets.UTF_8)
    }

    fun deleteRecursivelySafe(rootDir: File, targetDir: File): Boolean {
        val canonicalRoot = rootDir.canonicalFile.toPath()
        val canonicalTarget = targetDir.canonicalFile.toPath()
        require(canonicalTarget.startsWith(canonicalRoot) && canonicalTarget != canonicalRoot) {
            "Refusing to delete outside root: ${targetDir.path}"
        }
        return targetDir.deleteRecursively()
    }
}
