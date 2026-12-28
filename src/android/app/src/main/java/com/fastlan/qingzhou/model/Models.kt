package com.fastlan.qingzhou.model

import android.net.Uri
import com.fastlan.qingzhou.backend.model.FileVisibility

data class PublishedFile(
    val id: String,
    val name: String,
    val sizeBytes: Long?,
    val sourceUri: Uri,
    val visibility: FileVisibility = FileVisibility.PRIVATE
)

data class NearbyDevice(
    val id: String,
    val name: String,
    val platform: Platform,
    val httpPort: Int,
    val lastSeenEpochMillis: Long
)

enum class Platform { WINDOWS, ANDROID }

enum class PresenceState { ONLINE, DISCOVERING, OFFLINE }
