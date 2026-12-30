package com.fastlan.qingzhou.platform

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.os.Build
import android.net.Uri
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.fastlan.qingzhou.backend.model.DestinationUnavailableException
import com.fastlan.qingzhou.backend.model.FileContentSource
import com.fastlan.qingzhou.backend.model.PendingReceive
import com.fastlan.qingzhou.backend.model.ReceiveStore
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.OutputStream

/**
 * ReceiveStore backed directly by MediaStore.Downloads.
 *
 * Exactly one `IS_PENDING=1` item is inserted per started download in `Download/轻舟`, named
 * `.lanxfer-<uuid>.part`. Bytes are streamed straight into that item. On success the same item is
 * renamed to a non-conflicting final display name and published (`IS_PENDING=0`); on abort the same
 * item is deleted. No app cache, internal files, second copy or sidecar is ever created.
 *
 * MediaStore might only expose this app's own pending items, and additional path/name filters are
 * applied in code so cleanup never touches anything except our `.lanxfer-*.part` payloads.
 */
data class CompletedDownload(
    val uri: Uri,
    val name: String,
    val sizeBytes: Long,
    val addedAtEpochMillis: Long
)

class AndroidMediaStoreReceiveStore(
    private val contentResolver: ContentResolver,
    private val collectionUri: Uri = MediaStore.Downloads.EXTERNAL_CONTENT_URI,
    private val relativePath: String = Protocol.RECEIVE_RELATIVE_PATH
) : ReceiveStore {

    private val normalizedDirectory: String = relativePath.trimEnd('/') + "/"

    /** Lists completed downloads in this app's receive directory, newest first. */
    fun listCompletedDownloads(limit: Int = 200): List<CompletedDownload> {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            projection += MediaStore.MediaColumns.DATE_ADDED
        }
        val result = ArrayList<CompletedDownload>()
        try {
            contentResolver.query(
                collectionUri,
                projection.toTypedArray(),
                "${MediaStore.MediaColumns.IS_PENDING} = 0",
                null,
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val dateIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                if (idIndex < 0 || nameIndex < 0) return@use
                while (cursor.moveToNext() && result.size < limit) {
                    if (pathIndex >= 0 && normalizeDirectory(cursor.getString(pathIndex) ?: continue) != normalizedDirectory) continue
                    val name = cursor.getString(nameIndex) ?: continue
                    if (FileNamePolicy.isPartName(name)) continue
                    val uri = ContentUris.withAppendedId(collectionUri, cursor.getLong(idIndex))
                    val size = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
                    val added = if (dateIndex >= 0) cursor.getLong(dateIndex) * 1000L else 0L
                    result += CompletedDownload(uri, name, size, added)
                }
            }
        } catch (_: Exception) {
            // Query failures simply leave the history empty until the next refresh.
        }
        return result
    }

    override suspend fun createPending(desiredName: String): PendingReceive = withContext(Dispatchers.IO) {
        val safeDesired = FileNamePolicy.sanitize(desiredName)
        val partName = FileNamePolicy.newPartName()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, partName)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = try {
            contentResolver.insert(collectionUri, values)
        } catch (e: Exception) {
            throw DestinationUnavailableException("cannot insert pending download item", e)
        } ?: throw DestinationUnavailableException("insert returned no item")

        val output = try {
            contentResolver.openOutputStream(uri, "w")
        } catch (e: Exception) {
            deleteQuietly(uri)
            throw DestinationUnavailableException("cannot open pending download stream", e)
        } ?: run {
            deleteQuietly(uri)
            throw DestinationUnavailableException("provider returned no output stream")
        }
        AndroidPendingReceive(contentResolver, uri, output, safeDesired)
    }

    override suspend fun cleanupOrphanedPending(): Int = withContext(Dispatchers.IO) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.RELATIVE_PATH,
            MediaStore.MediaColumns.IS_PENDING
        )
        val selection = "${MediaStore.MediaColumns.IS_PENDING} = 1 AND ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
        val args = arrayOf("${Protocol.PART_PREFIX}%${Protocol.PART_SUFFIX}")
        val toDelete = ArrayList<Uri>()
        try {
            contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                val pendingIndex = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                if (idIndex < 0 || nameIndex < 0 || pathIndex < 0 || pendingIndex < 0) return@use
                while (cursor.moveToNext()) {
                    if (cursor.getInt(pendingIndex) != 1) continue
                    val directory = normalizeDirectory(cursor.getString(pathIndex) ?: continue)
                    if (directory != normalizedDirectory) continue
                    val name = cursor.getString(nameIndex) ?: continue
                    if (!FileNamePolicy.isPartName(name)) continue
                    toDelete += ContentUris.withAppendedId(collectionUri, cursor.getLong(idIndex))
                }
            }
        } catch (_: Exception) {
            return@withContext 0
        }
        var deleted = 0
        for (uri in toDelete) {
            val rows = try {
                contentResolver.delete(uri, null, null)
            } catch (_: Exception) {
                0
            }
            if (rows > 0) deleted++
        }
        deleted
    }

    private fun deleteQuietly(uri: Uri) {
        runCatching { contentResolver.delete(uri, null, null) }
    }

    private fun normalizeDirectory(path: String): String = path.trimEnd('/') + "/"

    private fun queryExistingNames(): Set<String> {
        val names = HashSet<String>()
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH)
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
        val args = arrayOf("$relativePath%")
        try {
            contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val pathIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                if (nameIndex < 0 || pathIndex < 0) return@use
                while (cursor.moveToNext()) {
                    val directory = normalizeDirectory(cursor.getString(pathIndex) ?: continue)
                    if (directory != normalizedDirectory) continue
                    val name = cursor.getString(nameIndex) ?: continue
                    names += name
                }
            }
        } catch (_: Exception) {
            // If the provider cannot answer, fall back to the sanitized desired name.
        }
        return names
    }

    private inner class AndroidPendingReceive(
        private val resolver: ContentResolver,
        private val uri: Uri,
        output: OutputStream,
        private val desiredName: String
    ) : PendingReceive {
        private val stream: OutputStream = output
        private val lock = Any()
        private var closed = false
        private var finished = false
        private var writtenBytes = 0L
        private var committedName: String? = null

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            // The download loop already runs on Dispatchers.IO and batches full buffers; avoid a
            // per-chunk coroutine context switch and lock/unlock round-trip on the hot path.
            synchronized(lock) {
                if (finished || closed) throw DestinationUnavailableException("pending download is closed")
                try {
                    stream.write(buffer, offset, length)
                    writtenBytes += length
                } catch (e: Exception) {
                    closeStreamLocked()
                    throw DestinationUnavailableException("writing pending download failed", e)
                }
            }
        }

        override suspend fun committedSource(fileId: String): FileContentSource? {
            val (name, size) = synchronized(lock) {
                if (!finished) return null
                val committed = committedName ?: return null
                committed to writtenBytes
            }
            // The app owns the MediaStore item it inserted, so its own content URI can be read back
            // when a browser upload is exposed on the public channel.
            return AndroidUriContentSource(
                fileId = fileId,
                name = name,
                contentResolver = resolver,
                uri = uri,
                sizeBytes = size,
                modifiedAtEpochMillis = System.currentTimeMillis()
            )
        }

        override suspend fun commit(): String = withContext(Dispatchers.IO) {
            try {
                synchronized(lock) {
                    if (finished) throw DestinationUnavailableException("pending download already finished")
                    closeStreamLocked()
                }
                val finalName = FileNamePolicy.resolveConflict(desiredName, queryExistingNames())
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, finalName)
                    put(MediaStore.MediaColumns.MIME_TYPE, guessMimeType(finalName))
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                val updated = resolver.update(uri, values, null, null)
                if (updated <= 0) throw DestinationUnavailableException("publishing pending download failed")
                synchronized(lock) {
                    committedName = finalName
                    finished = true
                }
                finalName
            } catch (e: CancellationException) {
                abortInternal()
                throw e
            } catch (e: Exception) {
                abortInternal()
                throw if (e is DestinationUnavailableException) e else DestinationUnavailableException("publishing pending download failed", e)
            }
        }

        override suspend fun abort() {
            withContext(NonCancellable + Dispatchers.IO) { abortInternal() }
        }

        private fun abortInternal() {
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
                runCatching { resolver.delete(uri, null, null) }
            }
        }

        private fun closeStreamLocked() {
            if (closed) return
            closed = true
            try {
                stream.flush()
            } catch (_: Exception) {
            }
            try {
                stream.close()
            } catch (_: Exception) {
            }
        }
    }

    private companion object {
        fun guessMimeType(fileName: String): String {
            val extension = fileName.substringAfterLast('.', "").lowercase()
            if (extension.isEmpty()) return "application/octet-stream"
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension) ?: "application/octet-stream"
        }
    }
}
