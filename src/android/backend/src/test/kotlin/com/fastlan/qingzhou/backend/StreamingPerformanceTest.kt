package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.FileVisibility
import com.fastlan.qingzhou.backend.model.TransferOutcome
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.protocol.Protocol
import com.fastlan.qingzhou.backend.session.BackendConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Streaming proofs and buffer-size comparison over real Ktor Server CIO + Client CIO on loopback.
 *
 * The test JVM is capped at 256 MiB (-Xmx), while the large-payload test streams far more than
 * that from a synthetic source into a verifying sink, so any accidental whole-body buffering in
 * the HTTP server, client, engine or sink fails the build.
 */
class StreamingPerformanceTest {
    private val mib = 1024L * 1024L

    private suspend fun withPair(
        bufferBytes: Int,
        storeB: com.fastlan.qingzhou.backend.model.ReceiveStore,
        block: suspend (com.fastlan.qingzhou.backend.session.QingzhouEngine, com.fastlan.qingzhou.backend.session.QingzhouEngine) -> Unit
    ) {
        val a = buildEngine("Bench-A", CountingReceiveStore(), config = BackendConfig(transferBufferBytes = bufferBytes))
        val b = buildEngine("Bench-B", storeB, config = BackendConfig(transferBufferBytes = bufferBytes))
        a.engine.startForeground()
        b.engine.startForeground()
        try {
            connectDevices(a, b)
            connectDevices(b, a)
            block(a.engine, b.engine)
        } finally {
            runCatching { b.engine.stopToBackground() }
            runCatching { a.engine.stopToBackground() }
            runCatching { b.engine.shutdown() }
            runCatching { a.engine.shutdown() }
        }
    }

    @Test
    fun streamsThreeHundredAndTwentyMiBWithSmallHeapAndNoFullBuffering() = runBlocking {
        val total = 320L * mib
        val store = VerifyingReceiveStore(total)
        withPair(Protocol.RECOMMENDED_TRANSFER_BUFFER_BYTES, store) { sender, receiver ->
            val source = PatternSource("large-payload.bin", total)
            val published = sender.publish(source, FileVisibility.PUBLIC)
            val started = System.nanoTime()
            val outcome = receiver.downloadRemoteFile(sender.localDevice.deviceId, published.fileId, published.name, published.sizeBytes)
            val elapsedMillis = (System.nanoTime() - started) / 1_000_000

            assertTrue("unexpected outcome $outcome", outcome is TransferOutcome.Completed)
            outcome as TransferOutcome.Completed
            assertEquals(total, outcome.bytes)
            assertEquals("large-payload.bin", outcome.savedFileName)
            assertEquals(total, store.bytes.get())
            assertTrue("streamed bytes did not match the generated pattern", store.patternOk)
            assertEquals(1, store.pendingCreated)
            assertEquals(1, source.openCount.get())
            assertEquals(1, source.closeCount.get())

            val throughput = if (elapsedMillis > 0) total * 1000.0 / (elapsedMillis * 1024.0 * 1024.0) else Double.MAX_VALUE
            println(
                "STREAMING_PROOF payloadMiB=${total / mib} heapMaxMiB=${Runtime.getRuntime().maxMemory() / mib} " +
                    "elapsedMs=$elapsedMillis throughputMiBPerSec=${"%.1f".format(throughput)}"
            )
            val snapshot = receiver.transfers.value.last()
            assertEquals(TransferPhase.COMPLETED, snapshot.phase)
            assertEquals(total, snapshot.bytesTransferred)
            assertEquals(total, snapshot.totalBytes)
        }
    }

    @Test
    fun compareBufferSizesAcrossMultipleRounds() = runBlocking {
        val payload = 96L * mib
        val rounds = 4
        val bufferSizes = listOf(64 * 1024, 256 * 1024, 512 * 1024, 1024 * 1024)
        println("BUFFER_BENCHMARK payloadMiB=${payload / mib} rounds=$rounds heapMaxMiB=${Runtime.getRuntime().maxMemory() / mib}")
        // One global warm-up pair so JIT and Ktor class loading do not favour later buffer sizes.
        withPair(Protocol.RECOMMENDED_TRANSFER_BUFFER_BYTES, CountingReceiveStore()) { sender, receiver ->
            val warmSource = PatternSource("global-warmup.bin", 32L * mib)
            val warmPublished = sender.publish(warmSource, FileVisibility.PUBLIC)
            val outcome = receiver.downloadRemoteFile(sender.localDevice.deviceId, warmPublished.fileId, warmPublished.name, warmPublished.sizeBytes)
            assertTrue(outcome is TransferOutcome.Completed)
        }
        for (bufferSize in bufferSizes) {
            val samples = ArrayList<Double>()
            val store = CountingReceiveStore()
            withPair(bufferSize, store) { sender, receiver ->
                val source = PatternSource("bench.bin", payload)
                val published = sender.publish(source, FileVisibility.PUBLIC)
                // Warm up connection pools and JIT once per buffer size (first 8 MiB not measured).
                val warmup = PatternSource("warmup.bin", 8L * mib)
                val warmupPublished = sender.publish(warmup, FileVisibility.PUBLIC)
                val warm = receiver.downloadRemoteFile(sender.localDevice.deviceId, warmupPublished.fileId, warmupPublished.name, warmupPublished.sizeBytes)
                assertTrue(warm is TransferOutcome.Completed)

                repeat(rounds) {
                    store.bytes.set(0)
                    val started = System.nanoTime()
                    val outcome = receiver.downloadRemoteFile(sender.localDevice.deviceId, published.fileId, published.name, published.sizeBytes)
                    val elapsedNanos = System.nanoTime() - started
                    assertTrue("unexpected $outcome", outcome is TransferOutcome.Completed)
                    assertEquals(payload, store.bytes.get())
                    val mibPerSec = payload.toDouble() / (1024.0 * 1024.0) / (elapsedNanos / 1_000_000_000.0)
                    samples += mibPerSec
                }
            }
            val sorted = samples.sorted()
            val median = (sorted[(sorted.size - 1) / 2] + sorted[sorted.size / 2]) / 2.0
            val best = sorted.last()
            println(
                "BUFFER_BENCHMARK bufferKiB=${bufferSize / 1024} roundsMiBPerSec=${samples.map { "%.1f".format(it) }} " +
                    "medianMiBPerSec=${"%.1f".format(median)} bestMiBPerSec=${"%.1f".format(best)}"
            )
            assertTrue("throughput unexpectedly low", median > 10.0)
        }
    }
}
