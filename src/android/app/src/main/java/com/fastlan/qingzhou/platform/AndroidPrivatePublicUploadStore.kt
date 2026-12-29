package com.fastlan.qingzhou.platform

import com.fastlan.qingzhou.backend.model.ContentStream
import com.fastlan.qingzhou.backend.model.ContentUnavailableException
import com.fastlan.qingzhou.backend.model.DestinationUnavailableException
import com.fastlan.qingzhou.backend.model.FileContentSource
import com.fastlan.qingzhou.backend.model.PendingReceive
import com.fastlan.qingzhou.backend.model.ReceiveStore
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/**
 * App-private storage for files uploaded through the browser public channel. Keeping them out of
 * the Downloads receive directory and the published list means they appear only on the public
 * channel, and an explicit download creates the user's copy in Download/轻舟.
 * The directory is wiped once per process start because the public channel is memory-only.
 */
class AndroidPrivatePublicUploadStore(private val directory: File) : ReceiveStore {
    override suspend fun createPending(desiredName: String): PendingReceive = withContext(Dispatchers.IO) {
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw DestinationUnavailableException("cannot create public upload directory")
        }
        val safeDesired = FileNamePolicy.sanitize(desiredName)
        val partFile = File(directory, FileNamePolicy.newPartName())
        val output = try {
            FileOutputStream(partFile)
        } catch (e: Exception) {
            throw DestinationUnavailableException("cannot open public upload payload", e)
        }
        PrivateUploadPending(partFile, output, safeDesired)
    }

    override suspend fun cleanupOrphanedPending(): Int = withContext(Dispatchers.IO) {
        if (!directory.isDirectory) return@withContext 0
        var removed = 0
        directory.listFiles()?.forEach { file ->
            if (file.isFile && runCatching { file.delete() }.getOrDefault(false)) removed++
        }
        removed
    }

    private inner class PrivateUploadPending(
        private val partFile: File,
        output: OutputStream,
        private val desiredName: String
    ) : PendingReceive {
        private val stream: OutputStream = output
        private val lock = Any()
        private var closed = false
        private var finished = false
        private var committedName: String? = null

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            withContext(Dispatchers.IO) {
                synchronized(lock) {
                    if (finished || closed) throw DestinationUnavailableException("public upload payload is closed")
                    try {
                        stream.write(buffer, offset, length)
                    } catch (e: Exception) {
                        closeStreamLocked()
                        throw DestinationUnavailableException("writing public upload failed", e)
                    }
                }
            }
        }

        override suspend fun commit(): String = withContext(Dispatchers.IO) {
            synchronized(lock) {
                if (finished) throw DestinationUnavailableException("public upload payload already finished")
                closeStreamLocked()
            }
            val finalName = FileNamePolicy.resolveConflict(desiredName, directory.list()?.toList().orEmpty())
            val finalFile = File(directory, finalName)
            if (!partFile.renameTo(finalFile)) {
                throw DestinationUnavailableException("publishing public upload failed")
            }
            synchronized(lock) {
                committedName = finalName
                finished = true
            }
            finalName
        }

        override suspend fun abort() {
            withContext(Dispatchers.IO) {
                val shouldDelete = synchronized(lock) {
                    if (finished) {
                        false
                    } else {
                        finished = true
                        closeStreamLocked()
                        true
                    }
                }
                if (shouldDelete) {
                    runCatching { partFile.delete() }
                }
            }
        }

        override suspend fun committedSource(fileId: String): FileContentSource? {
            val (name, file) = synchronized(lock) {
                if (!finished) return null
                val committed = committedName ?: return null
                committed to File(directory, committed)
            }
            return PrivateFileContentSource(fileId, name, file)
        }

        private fun closeStreamLocked() {
            if (closed) return
            closed = true
            runCatching { stream.flush() }
            runCatching { stream.close() }
        }
    }

    private class PrivateFileContentSource(
        override val fileId: String,
        override val name: String,
        private val file: File
    ) : FileContentSource {
        override val sizeBytes: Long? get() = file.length().takeIf { file.exists() }
        override val modifiedAtEpochMillis: Long? get() = file.lastModified().takeIf { it > 0 }

        override suspend fun open(): ContentStream = withContext(Dispatchers.IO) {
            val opened = try {
                FileInputStream(file)
            } catch (e: Exception) {
                throw ContentUnavailableException("cannot open public upload", e)
            }
            val length = file.length().takeIf { it >= 0 }
            object : ContentStream {
                override val input: InputStream = opened
                override val lengthBytes: Long? = length
                override fun close() {
                    runCatching { opened.close() }
                }
            }
        }
    }
}
