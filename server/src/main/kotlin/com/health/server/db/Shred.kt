package com.health.server.db

import com.health.server.util.Random
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption

/**
 * Removing a file that held unencrypted data: overwritten once with random bytes, flushed to the
 * disk, then deleted. On an ordinary disk that leaves nothing to read back. SSDs (which move
 * writes around) and copy-on-write filesystems or snapshots (btrfs, ZFS, APFS) may still keep old
 * blocks, so it's the best a program can do, not a guarantee: full-disk encryption is what covers those.
 */
object Shred {
    private const val CHUNK = 1 shl 20

    /** Shreds [file] if it's there; true once it's gone. */
    fun file(file: File): Boolean {
        if (!file.exists()) return true
        if (file.isFile && file.length() > 0) {
            runCatching {
                RandomAccessFile(file, "rw").use { raf ->
                    val length = raf.length()
                    var written = 0L
                    while (written < length) {
                        val count = minOf(CHUNK.toLong(), length - written).toInt()
                        raf.write(Random.bytes(count))
                        written += count
                    }
                    raf.fd.sync()
                }
            }
        }
        return file.delete() || !file.exists()
    }

    /** Flushes [file]'s contents to the disk. */
    fun sync(file: File) {
        FileChannel.open(file.toPath(), StandardOpenOption.WRITE).use { it.force(true) }
    }

    /** Flushes a folder's entries (a rename in it) to the disk, where the system allows it. */
    fun syncFolder(folder: File) {
        runCatching { FileChannel.open(folder.toPath(), StandardOpenOption.READ).use { it.force(true) } }
    }

    /** Makes an empty file only this server's user can read (before anything goes in). */
    fun createPrivate(file: File) {
        val path = file.toPath()
        val made = runCatching {
            Files.createFile(path, java.nio.file.attribute.PosixFilePermissions.asFileAttribute(java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")))
        }.isSuccess
        if (!made) {
            if (!file.exists()) file.createNewFile()
            runCatching { Files.setPosixFilePermissions(path, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
        }
    }
}
