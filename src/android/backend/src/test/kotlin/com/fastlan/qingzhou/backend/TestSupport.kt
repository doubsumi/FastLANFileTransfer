package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.ContentStream
import com.fastlan.qingzhou.backend.model.ContentUnavailableException
import com.fastlan.qingzhou.backend.model.DestinationUnavailableException
import com.fastlan.qingzhou.backend.model.DevicePlatform
import com.fastlan.qingzhou.backend.model.DiscoveredDevice
import com.fastlan.qingzhou.backend.model.FileContentSource
import com.fastlan.qingzhou.backend.model.LocalDevice
import com.fastlan.qingzhou.backend.model.PendingReceive
import com.fastlan.qingzhou.backend.model.ReceiveStore
import com.fastlan.qingzhou.backend.net.DeviceDiscoveryService
import com.fastlan.qingzhou.backend.net.LanInterface
import com.fastlan.qingzhou.backend.net.NetworkEnvironment
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.session.BackendConfig
import com.fastlan.qingzhou.backend.session.QingzhouEngine
import com.fastlan.qingzhou.backend.transfer.FileNamePolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MutableClock(start: Long = System.currentTimeMillis()) {
    private val value = AtomicLong(start)
    val now: Long get() = value.get()
    fun advance(ms: Long) {
        value.addAndGet(ms)
    }
}

fun loopbackEnvironment(): NetworkEnvironment {
    val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
    return NetworkEnvironment { listOf(LanInterface("wlan0", loopback, 8, loopback)) }
}

class FakeDiscovery : DeviceDiscoveryService {
    private val _devices = kotlinx.coroutines.flow.MutableStateFlow<List<DiscoveredDevice>>(emptyList())
    override val devices: kotlinx.coroutines.flow.StateFlow<List<DiscoveredDevice>> = _devices
    @Volatile var started = false
    @Volatile var lastHttpPort = -1
    var startCalls = 0
    var stopCalls = 0
    var failOnStart: Exception? = null

    override suspend fun start(httpPort: Int) {
        failOnStart?.let { throw it }
        started = true
        lastHttpPort = httpPort
        startCalls++
    }

    override suspend fun stop() {
        started = false
        stopCalls++
        _devices.value = emptyList()
    }

    fun add(device: DiscoveredDevice) {
        _devices.value = _devices.value.filterNot { it.deviceId == device.deviceId } + device
    }

    fun remove(deviceId: String) {
        _devices.value = _devices.value.filterNot { it.deviceId == deviceId }
    }

    fun clear() {
        _devices.value = emptyList()
    }
}

/** In-memory ReceiveStore fake that records every lifecycle transition for assertions. */
class MemoryReceiveStore : ReceiveStore {
    enum class State { WRITING, COMMITTED, ABORTED }

    inner class FakePending(val id: String, val desiredName: String, val pendingName: String) : PendingReceive {
        val data = ByteArrayOutputStream()
        @Volatile var state: State = State.WRITING
        @Volatile var writeCalls = 0
        @Volatile var bytesWritten = 0L
        @Volatile var failAfterBytes: Long? = null
        @Volatile var gate: CompletableDeferred<Unit>? = null
        @Volatile var firstWrite: CompletableDeferred<Unit>? = null
        @Volatile var delayPerWriteMillis: Long = 0
        @Volatile var committedName: String? = null

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            writeCalls++
            firstWrite?.complete(Unit)
            gate?.await()
            if (delayPerWriteMillis > 0) delay(delayPerWriteMillis)
            synchronized(this@MemoryReceiveStore) {
                if (state != State.WRITING) throw IOException("pending payload is closed")
                val limit = failAfterBytes
                if (limit != null && bytesWritten + length > limit) {
                    throw DestinationUnavailableException("simulated disk full")
                }
                data.write(buffer, offset, length)
                bytesWritten += length
            }
        }

        override suspend fun commit(): String {
            if (failCommit) throw DestinationUnavailableException("simulated commit failure")
            return this@MemoryReceiveStore.commit(this)
        }

        override suspend fun abort() {
            this@MemoryReceiveStore.abort(this)
        }

        override suspend fun committedSource(fileId: String): FileContentSource? {
            val name = committedName ?: return null
            val bytes = synchronized(this@MemoryReceiveStore) {
                committed.firstOrNull { it.finalName == name }?.bytes
            } ?: return null
            return BytesSource(name = name, data = bytes, fileId = fileId)
        }
    }

    data class CommittedFile(val finalName: String, val bytes: ByteArray)

    private val lock = Any()
    val active = LinkedHashMap<String, FakePending>()
    val created = ArrayList<FakePending>()
    val committed = ArrayList<CommittedFile>()
    val existingNames = HashSet<String>()
    var cleanupCalls = 0
    var cleanupResult = 0
    var createdCount = 0
    var gateWrites: CompletableDeferred<Unit>? = null
    var failCommit = false
    var failAfterBytes: Long? = null
    var delayPerWriteMillis = 0L
    var failCreate = false
    private var pendingSequence = 0

    override suspend fun createPending(desiredName: String): PendingReceive {
        if (failCreate) throw DestinationUnavailableException("simulated storage unavailable")
        synchronized(lock) {
            val safeDesired = FileNamePolicy.sanitize(desiredName)
            val id = "p${++pendingSequence}"
            val partName = FileNamePolicy.newPartName()
            val pending = FakePending(id, safeDesired, partName)
            pending.gate = gateWrites
            pending.failAfterBytes = failAfterBytes
            pending.delayPerWriteMillis = delayPerWriteMillis
            active[id] = pending
            created += pending
            createdCount++
            return pending
        }
    }

    override suspend fun cleanupOrphanedPending(): Int {
        synchronized(lock) {
            cleanupCalls++
            return cleanupResult
        }
    }

    fun commit(pending: FakePending): String = synchronized(lock) {
        check(pending.state == State.WRITING) { "pending is not writable" }
        val finalName = FileNamePolicy.resolveConflict(pending.desiredName, existingNames)
        existingNames += finalName
        committed += CommittedFile(finalName, pending.data.toByteArray())
        pending.committedName = finalName
        pending.state = State.COMMITTED
        active.remove(pending.id)
        finalName
    }

    fun abort(pending: FakePending) = synchronized(lock) {
        if (pending.state == State.WRITING) {
            pending.state = State.ABORTED
            active.remove(pending.id)
        }
    }

    fun activeCount(): Int = synchronized(lock) { active.size }
    fun committedCount(): Int = synchronized(lock) { committed.size }
    fun committedBytes(name: String): ByteArray? = synchronized(lock) { committed.firstOrNull { it.finalName == name }?.bytes }
}

/** A FileContentSource backed by a byte array or a repeated byte, with failure/cancellation hooks. */
class BytesSource(
    override val name: String,
    private val data: ByteArray? = null,
    private val repeatedByte: Byte? = null,
    private val totalSize: Long = data?.size?.toLong() ?: 0L,
    override val sizeBytes: Long? = totalSize.takeIf { it >= 0 },
    override val modifiedAtEpochMillis: Long? = 1_700_000_000_000L,
    override val fileId: String = UUID.randomUUID().toString(),
    private val declaredLength: Long? = sizeBytes,
    private val failOpen: Boolean = false,
    private val failReadAfter: Long? = null,
    private val chunkSize: Int = 256 * 1024,
    private val chunkDelayMillis: Long = 0L,
    private val holdAfterBytes: Long? = null,
    private val holdLatch: CountDownLatch? = null
) : FileContentSource {
    val openCount = AtomicInteger(0)
    val closeCount = AtomicInteger(0)
    val bytesRead = AtomicLong(0)
    @Volatile var lastInputClosed = false

    override suspend fun open(): ContentStream {
        openCount.incrementAndGet()
        if (failOpen) throw ContentUnavailableException("simulated source unavailable")
        val input = object : InputStream() {
            private var pos = 0L
            private var held = false
            private var closed = false

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (closed) throw IOException("closed")
                if (len == 0) return 0
                if (pos >= totalSize) return -1
                val holdAt = holdAfterBytes
                if (!held && holdAt != null && pos >= holdAt) {
                    held = true
                    holdLatch?.await(5, TimeUnit.SECONDS)
                }
                val failAt = failReadAfter
                if (failAt != null && pos >= failAt) throw IOException("simulated read failure")
                val max = minOf(len.toLong(), totalSize - pos, chunkSize.toLong()).toInt().coerceAtLeast(1)
                val array = data
                if (array != null) {
                    System.arraycopy(array, pos.toInt(), b, off, max)
                } else {
                    val value = repeatedByte ?: 0
                    var i = 0
                    while (i < max) {
                        val block = minOf(max - i, 1024)
                        java.util.Arrays.fill(b, off + i, off + i + block, value)
                        i += block
                    }
                }
                pos += max
                bytesRead.addAndGet(max.toLong())
                if (chunkDelayMillis > 0) {
                    try {
                        Thread.sleep(chunkDelayMillis)
                    } catch (_: InterruptedException) {
                    }
                }
                return max
            }

            override fun close() {
                closed = true
                lastInputClosed = true
                closeCount.incrementAndGet()
                holdLatch?.countDown()
            }
        }
        return object : ContentStream {
            override val input: InputStream = input
            override val lengthBytes: Long? = declaredLength
            override fun close() {
                input.close()
            }
        }
    }
}

/** Deterministic pattern shared by SyntheticPatternSource and VerifyingReceiveStore. */
object TransferPattern {
    const val BLOCK_SIZE = 65_536
    private val block = ByteArray(BLOCK_SIZE) { index -> ((index * 31 + 7) and 0xFF).toByte() }

    fun byteAt(position: Long): Byte = block[(position and (BLOCK_SIZE - 1).toLong()).toInt()]

    fun verify(buffer: ByteArray, offset: Int, length: Int, globalPosition: Long): Boolean {
        var i = 0
        var pos = globalPosition and (BLOCK_SIZE - 1).toLong()
        while (i < length) {
            val chunk = minOf(length - i, BLOCK_SIZE - pos.toInt())
            for (j in 0 until chunk) {
                if (buffer[offset + i + j] != block[pos.toInt() + j]) return false
            }
            i += chunk
            pos = (pos + chunk) and (BLOCK_SIZE - 1).toLong()
        }
        return true
    }
}

/**
 * Streams [totalBytes] of [TransferPattern] without allocating the file in memory. Used by
 * streaming tests and throughput benchmarks.
 */
class PatternSource(
    override val name: String,
    private val totalBytes: Long,
    override val fileId: String = UUID.randomUUID().toString()
) : FileContentSource {
    override val sizeBytes: Long? = totalBytes
    override val modifiedAtEpochMillis: Long? = 1_700_000_000_000L
    val openCount = AtomicInteger(0)
    val closeCount = AtomicInteger(0)

    override suspend fun open(): ContentStream {
        openCount.incrementAndGet()
        val input = object : InputStream() {
            private var position = 0L

            override fun read(): Int {
                if (position >= totalBytes) return -1
                return TransferPattern.byteAt(position++).toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (position >= totalBytes) return -1
                val count = minOf(len.toLong(), totalBytes - position).toInt()
                var i = 0
                var p = position and (TransferPattern.BLOCK_SIZE - 1).toLong()
                while (i < count) {
                    val chunk = minOf(count - i, TransferPattern.BLOCK_SIZE - p.toInt())
                    for (j in 0 until chunk) b[off + i + j] = TransferPattern.byteAt(p + j)
                    i += chunk
                    p = (p + chunk) and (TransferPattern.BLOCK_SIZE - 1).toLong()
                }
                position += count
                return count
            }

            override fun close() {
                closeCount.incrementAndGet()
            }
        }
        return object : ContentStream {
            override val input: InputStream = input
            override val lengthBytes: Long? = totalBytes
            override fun close() {
                input.close()
            }
        }
    }
}

/** Verifies the streamed pattern chunk by chunk without keeping the file; proves bounded memory. */
class VerifyingReceiveStore(private val expectedTotal: Long) : ReceiveStore {
    var pendingCreated = 0
    var committedName: String? = null
    var aborted = false
    val bytes = AtomicLong(0)
    @Volatile var patternOk = true

    override suspend fun createPending(desiredName: String): PendingReceive {
        pendingCreated++
        return object : PendingReceive {
            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
                val position = bytes.get()
                if (!TransferPattern.verify(buffer, offset, length, position)) patternOk = false
                bytes.addAndGet(length.toLong())
            }

            override suspend fun commit(): String {
                if (bytes.get() != expectedTotal) throw DestinationUnavailableException("size mismatch")
                committedName = FileNamePolicy.sanitize(desiredName)
                return committedName!!
            }

            override suspend fun abort() {
                aborted = true
            }
        }
    }

    override suspend fun cleanupOrphanedPending(): Int = 0
}

/** Just counts bytes; used for buffer-size throughput benchmarks. */
class CountingReceiveStore : ReceiveStore {
    val bytes = AtomicLong(0)
    override suspend fun createPending(desiredName: String): PendingReceive = object : PendingReceive {
        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            bytes.addAndGet(length.toLong())
        }

        override suspend fun commit(): String = FileNamePolicy.sanitize(desiredName)

        override suspend fun abort() {}
    }

    override suspend fun cleanupOrphanedPending(): Int = 0
}

class EngineRig(
    val engine: QingzhouEngine,
    val discovery: FakeDiscovery,
    val store: ReceiveStore,
    val publicUploadStore: ReceiveStore
)

fun buildEngine(
    name: String,
    store: ReceiveStore,
    discovery: FakeDiscovery = FakeDiscovery(),
    config: BackendConfig = BackendConfig(),
    deviceId: String = UUID.randomUUID().toString(),
    publicUploadStore: ReceiveStore = MemoryReceiveStore()
): EngineRig = EngineRig(
    engine = QingzhouEngine(
        localDevice = LocalDevice(deviceId, name, DevicePlatform.ANDROID, Protocol.APP_VERSION),
        receiveStore = store,
        publicUploadStore = publicUploadStore,
        networkEnvironment = loopbackEnvironment(),
        config = config,
        clock = System::currentTimeMillis,
        discovery = discovery
    ),
    discovery = discovery,
    store = store,
    publicUploadStore = publicUploadStore
)

fun deviceOf(rig: EngineRig, name: String = rig.engine.localDevice.deviceName, host: String = "127.0.0.1", now: Long = System.currentTimeMillis()): DiscoveredDevice =
    DiscoveredDevice(
        deviceId = rig.engine.localDevice.deviceId,
        deviceName = name,
        platform = DevicePlatform.ANDROID,
        hostAddress = host,
        httpPort = rig.engine.status.value.httpPort ?: error("engine not started"),
        lastSeenEpochMillis = now,
        appVersion = Protocol.APP_VERSION
    )

suspend fun waitUntil(timeoutMillis: Long = 5_000, description: String = "condition", condition: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMillis * 1_000_000
    while (!condition()) {
        if (System.nanoTime() > deadline) throw AssertionError("Timed out waiting for $description")
        delay(10)
    }
}

val rawHttp: HttpClient = HttpClient.newBuilder()
    .connectTimeout(Duration.ofSeconds(3))
    .version(HttpClient.Version.HTTP_1_1)
    .build()

fun httpGet(url: String): HttpResponse<ByteArray> =
    rawHttp.send(HttpRequest.newBuilder(java.net.URI.create(url)).GET().timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofByteArray())

fun httpPost(url: String, body: String, contentType: String = "application/json; charset=utf-8"): HttpResponse<ByteArray> =
    rawHttp.send(
        HttpRequest.newBuilder(java.net.URI.create(url))
            .header("Content-Type", contentType)
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .timeout(Duration.ofSeconds(10))
            .build(),
        HttpResponse.BodyHandlers.ofByteArray()
    )

fun HttpRequest.Builder.postBytes(url: String, body: ByteArray): HttpRequest =
    java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
        .header("Content-Type", "application/json")
        .POST(java.net.http.HttpRequest.BodyPublishers.ofByteArray(body))
        .timeout(Duration.ofSeconds(10))
        .build()

/** Builds an offer JSON string for raw HTTP tests. */
fun offerJson(
    offerId: String = UUID.randomUUID().toString(),
    sourceDeviceId: String,
    sourceDeviceName: String = "PC-A",
    fileId: String = UUID.randomUUID().toString(),
    fileName: String = "photo.jpg",
    fileSize: Long? = 1024L,
    expiresAt: String = com.fastlan.qingzhou.backend.protocol.IsoTime.format(System.currentTimeMillis() + 60_000),
    sourceHttpPort: Int? = 1,
    inviteToken: String = "a".repeat(64),
    extra: String = ""
): String {
    val sizeField = if (fileSize == null) "null" else fileSize.toString()
    val portField = if (sourceHttpPort == null) "null" else sourceHttpPort.toString()
    return """{"offerId":"$offerId","sourceDeviceId":"$sourceDeviceId","sourceDeviceName":"$sourceDeviceName","fileId":"$fileId","fileName":"$fileName","fileSize":$sizeField,"expiresAt":"$expiresAt","sourceHttpPort":$portField,"inviteToken":"$inviteToken"$extra}"""
}

fun jsonField(json: String, field: String): String? {
    val regex = Regex("\"$field\"\\s*:\\s*(\"((?:[^\"\\\\]|\\\\.)*)\"|-?\\d+|null|true|false)")
    val match = regex.find(json) ?: return null
    val raw = match.groupValues[1]
    return if (raw.startsWith("\"")) raw.substring(1, raw.length - 1) else raw
}

/** Adds [target] to [observer]'s fake discovery list using its actual loopback HTTP port. */
fun connectDevices(observer: EngineRig, target: EngineRig) {
    observer.discovery.add(
        DiscoveredDevice(
            deviceId = target.engine.localDevice.deviceId,
            deviceName = target.engine.localDevice.deviceName,
            platform = target.engine.localDevice.platform,
            hostAddress = "127.0.0.1",
            httpPort = target.engine.status.value.httpPort ?: error("target engine is not online"),
            lastSeenEpochMillis = System.currentTimeMillis(),
            appVersion = target.engine.localDevice.appVersion
        )
    )
}
