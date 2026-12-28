package com.fastlan.qingzhou.platform

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.fastlan.qingzhou.backend.model.ContentStream
import com.fastlan.qingzhou.backend.model.ContentUnavailableException
import com.fastlan.qingzhou.backend.model.FileContentSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream

data class AndroidFileMetadata(
    val displayName: String,
    val sizeBytes: Long?,
    val modifiedAtEpochMillis: Long?
)

/**
 * Reads only OpenableColumns / DocumentsContract metadata. No persistable URI permission is taken;
 * the URI stays in memory for this session only.
 */
object AndroidFileMetadataReader {
    fun read(resolver: ContentResolver, uri: Uri): AndroidFileMetadata {
        require(uri.scheme == "content") { "only content:// URIs can be published" }
        var name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "未命名文件"
        var size: Long? = null
        var modified: Long? = null

        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                    cursor.getString(nameIndex)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    val value = cursor.getLong(sizeIndex)
                    if (value >= 0) size = value
                }
            }
        }

        // Many providers expose last_modified through the DocumentsContract columns.
        try {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (index >= 0 && !cursor.isNull(index)) {
                        val value = cursor.getLong(index)
                        if (value > 0) modified = value
                    }
                }
            }
        } catch (_: Exception) {
            // Optional metadata only.
        }
        return AndroidFileMetadata(name, size, modified)
    }
}

/**
 * Streams a published `content://` URI through ContentResolver only when a peer actually asks for
 * the content. The AssetFileDescriptor offset/length is honored by createInputStream(); when the
 * provider reports UNKNOWN_LENGTH the HTTP layer falls back to chunked encoding without scanning.
 * No copy, cache or persisted permission is created.
 */
class AndroidUriContentSource(
    override val fileId: String,
    override val name: String,
    private val contentResolver: ContentResolver,
    private val uri: Uri,
    override val sizeBytes: Long?,
    override val modifiedAtEpochMillis: Long?
) : FileContentSource {
    override suspend fun open(): ContentStream = withContext(Dispatchers.IO) {
        val descriptor = try {
            contentResolver.openAssetFileDescriptor(uri, "r")
        } catch (e: Exception) {
            throw ContentUnavailableException("cannot open published URI", e)
        } ?: throw ContentUnavailableException("provider returned no descriptor")
        val input: InputStream = try {
            descriptor.createInputStream()
        } catch (e: Exception) {
            runCatching { descriptor.close() }
            throw ContentUnavailableException("cannot create content stream", e)
        }
        val length = descriptor.length.takeIf { it >= 0 }
        object : ContentStream {
            override val input: InputStream = input
            override val lengthBytes: Long? = length
            override fun close() {
                runCatching { input.close() }
                runCatching { descriptor.close() }
            }
        }
    }
}
