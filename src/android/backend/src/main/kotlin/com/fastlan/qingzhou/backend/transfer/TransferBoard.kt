package com.fastlan.qingzhou.backend.transfer

import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.model.TransferSnapshot
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Computes transfer speed as (bytes now - bytes one second ago) / elapsed. Call [sample] once per
 * progress tick; the value stabilises after the first second.
 */
class SpeedMeter(private val windowMillis: Long = 1_000L) {
    private class Sample(val timeMillis: Long, val bytes: Long)

    private val samples = ArrayDeque<Sample>()

    fun sample(nowMillis: Long, totalBytes: Long): Long {
        samples.addLast(Sample(nowMillis, totalBytes))
        while (samples.size > 2 && nowMillis - samples.first().timeMillis > windowMillis) {
            samples.removeFirst()
        }
        val oldest = samples.first()
        val elapsed = nowMillis - oldest.timeMillis
        if (elapsed < 250L) return 0
        val delta = totalBytes - oldest.bytes
        if (delta <= 0) return 0
        return delta * 1_000L / elapsed
    }

    fun reset() = samples.clear()
}

/** Mutable counter for one in-flight transfer. Chunk loops only touch atomics. */
class TransferControl internal constructor(
    val transferId: String,
    val direction: TransferDirection,
    val fileName: String,
    val peerDeviceId: String?,
    val peerDeviceName: String,
    initialTotalBytes: Long?,
    val offerId: String?,
    val startedAtEpochMillis: Long
) {
    private val bytes = AtomicLong(0)
    private val speedMeter = SpeedMeter()

    @Volatile
    internal var phase: TransferPhase = TransferPhase.CONNECTING

    @Volatile
    internal var totalBytes: Long? = initialTotalBytes

    @Volatile
    internal var errorCode: ErrorCode? = null

    @Volatile
    internal var userMessage: String? = null

    @Volatile
    internal var savedFileName: String? = null

    @Volatile
    internal var finishedAtEpochMillis: Long? = null

    @Volatile
    internal var bytesPerSecond: Long = 0

    fun addBytes(count: Int) {
        if (count > 0) bytes.addAndGet(count.toLong())
    }

    fun bytesTransferred(): Long = bytes.get()

    fun updateTotalBytes(total: Long?) {
        if (total != null && total >= 0) totalBytes = total
    }

    /** Called from the shared progress ticker (at most 4 Hz). */
    internal fun sample(nowMillis: Long) {
        bytesPerSecond = speedMeter.sample(nowMillis, bytes.get())
    }

    internal fun snapshot(): TransferSnapshot = TransferSnapshot(
        transferId = transferId,
        direction = direction,
        phase = phase,
        fileName = fileName,
        peerDeviceId = peerDeviceId,
        peerDeviceName = peerDeviceName,
        bytesTransferred = bytes.get(),
        totalBytes = totalBytes,
        bytesPerSecond = bytesPerSecond,
        errorCode = errorCode,
        userMessage = userMessage,
        savedFileName = savedFileName,
        offerId = offerId,
        startedAtEpochMillis = startedAtEpochMillis,
        finishedAtEpochMillis = finishedAtEpochMillis
    )
}

/**
 * In-memory board of active and recently finished transfers. Progress is emitted only by a
 * single 250 ms ticker, which caps UI updates at four per second regardless of chunk rate.
 * Finished entries are transient UI feedback only; nothing is persisted.
 */
class TransferBoard(
    private val clock: () -> Long,
    private val scope: CoroutineScope,
    private val tickerIntervalMillis: Long = 250L,
    private val maxFinishedEntries: Int = 8
) {
    private val lock = Any()
    private val active = LinkedHashMap<String, TransferControl>()
    private val finished = ArrayDeque<TransferSnapshot>()
    private var tickerJob: Job? = null

    private val _transfers = MutableStateFlow<List<TransferSnapshot>>(emptyList())
    val transfers: StateFlow<List<TransferSnapshot>> = _transfers.asStateFlow()

    fun begin(
        transferId: String,
        direction: TransferDirection,
        fileName: String,
        peerDeviceId: String?,
        peerDeviceName: String,
        totalBytes: Long?,
        offerId: String? = null
    ): TransferControl {
        val control = TransferControl(
            transferId = transferId,
            direction = direction,
            fileName = fileName,
            peerDeviceId = peerDeviceId,
            peerDeviceName = peerDeviceName,
            initialTotalBytes = totalBytes,
            offerId = offerId,
            startedAtEpochMillis = clock()
        )
        synchronized(lock) {
            active[transferId] = control
            _transfers.value = buildListLocked()
        }
        ensureTicker()
        return control
    }

    fun markTransferring(control: TransferControl) {
        synchronized(lock) {
            if (active.containsKey(control.transferId)) control.phase = TransferPhase.TRANSFERRING
        }
    }

    fun complete(control: TransferControl, savedFileName: String? = null) {
        finish(control, TransferPhase.COMPLETED, null, null, savedFileName)
    }

    fun fail(control: TransferControl, errorCode: ErrorCode, userMessage: String) {
        finish(control, TransferPhase.FAILED, errorCode, userMessage, null)
    }

    fun cancel(control: TransferControl, userMessage: String) {
        finish(control, TransferPhase.CANCELLED, null, userMessage, null)
    }

    /** Terminal transition. Safe to call once; later calls are ignored. */
    private fun finish(
        control: TransferControl,
        phase: TransferPhase,
        errorCode: ErrorCode?,
        userMessage: String?,
        savedFileName: String?
    ) {
        synchronized(lock) {
            val removed = active.remove(control.transferId) ?: return
            removed.phase = phase
            removed.errorCode = errorCode
            removed.userMessage = userMessage
            removed.savedFileName = savedFileName
            removed.finishedAtEpochMillis = clock()
            // Sample final speed so the last snapshot is coherent.
            removed.sample(removed.finishedAtEpochMillis!!)
            finished.addLast(removed.snapshot())
            while (finished.size > maxFinishedEntries) finished.removeFirst()
            if (active.isEmpty()) {
                tickerJob?.cancel()
                tickerJob = null
            }
            _transfers.value = buildListLocked()
        }
    }

    fun clearFinished() {
        synchronized(lock) {
            finished.clear()
            _transfers.value = buildListLocked()
        }
    }

    /** Drops finished history when the service leaves the foreground. Active transfers stay visible. */
    fun clearFinishedQuietly() = clearFinished()

    fun activeControls(): List<TransferControl> = synchronized(lock) { active.values.toList() }

    private fun ensureTicker() {
        synchronized(lock) {
            if (tickerJob?.isActive == true) return
            tickerJob = scope.launch {
                while (isActive) {
                    delay(tickerIntervalMillis)
                    tick()
                }
            }
        }
    }

    private fun tick() {
        synchronized(lock) {
            if (active.isEmpty()) return
            val now = clock()
            for (control in active.values) control.sample(now)
            _transfers.value = buildListLocked()
        }
    }

    private fun buildListLocked(): List<TransferSnapshot> {
        val result = ArrayList<TransferSnapshot>(active.size + finished.size)
        for (control in active.values) result += control.snapshot()
        for (entry in finished) result += entry
        return result
    }
}
