package com.fastlan.qingzhou.backend

import com.fastlan.qingzhou.backend.model.TransferDirection
import com.fastlan.qingzhou.backend.model.TransferPhase
import com.fastlan.qingzhou.backend.protocol.ErrorCode
import com.fastlan.qingzhou.backend.transfer.SpeedMeter
import com.fastlan.qingzhou.backend.transfer.TransferBoard
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TransferBoardTest {
    @Test
    fun speedMeterUsesRollingOneSecondWindow() {
        val meter = SpeedMeter(windowMillis = 1_000)
        assertEquals(0L, meter.sample(0, 0))
        assertEquals(1_000_000L, meter.sample(250, 250_000))
        assertEquals(1_000_000L, meter.sample(500, 500_000))
        assertEquals(1_000_000L, meter.sample(1_250, 1_250_000))
        assertEquals(0L, meter.sample(2_500, 1_250_000))
    }

    @Test
    fun speedMeterIgnoresSub250msJitter() {
        val meter = SpeedMeter()
        assertEquals(0L, meter.sample(100, 10_000))
        assertEquals(0L, meter.sample(200, 20_000))
    }

    @Test
    fun progressIsEmittedAtMostFourTimesPerSecondAndTerminalIsImmediate() = runTest {
        val base = 1_800_000_000_000L
        val board = TransferBoard({ base + testScheduler.currentTime }, backgroundScope, tickerIntervalMillis = 250, maxFinishedEntries = 3)
        val emissions = ArrayList<List<com.fastlan.qingzhou.backend.model.TransferSnapshot>>()
        val collector = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            board.transfers.toList(emissions)
        }
        emissions.clear()

        val control = board.begin("t1", TransferDirection.RECEIVE, "movie.bin", "peer-1", "Phone", 10_000_000L)
        assertEquals(1, emissions.size)
        assertEquals(TransferPhase.CONNECTING, board.transfers.value.single().phase)

        board.markTransferring(control)
        // A hot loop adds a chunk every millisecond: 1000 chunks in one second.
        val feeder = backgroundScope.launch {
            repeat(1_000) {
                control.addBytes(1_024)
                delay(1)
            }
        }
        advanceTimeBy(1_001)
        feeder.join()

        // initial + four ticks (250, 500, 750, 1000); markTransferring does not emit by itself
        assertEquals(5, emissions.size)
        val lastProgress = board.transfers.value.single()
        assertEquals(TransferPhase.TRANSFERRING, lastProgress.phase)
        assertEquals(1_024_000L, lastProgress.bytesTransferred)
        assertTrue(lastProgress.bytesPerSecond > 0)

        board.complete(control, "movie.bin")
        assertEquals(6, emissions.size)
        val terminal = board.transfers.value.single()
        assertEquals(TransferPhase.COMPLETED, terminal.phase)
        assertEquals("movie.bin", terminal.savedFileName)
        assertNull(terminal.errorCode)
        assertFalse(terminal.isActive)
        collector.cancel()
    }

    @Test
    fun finishedEntriesAreBoundedAndClearable() = runTest {
        val board = TransferBoard({ 1_000L }, backgroundScope, tickerIntervalMillis = 250, maxFinishedEntries = 3)
        for (i in 1..5) {
            val control = board.begin("t$i", TransferDirection.RECEIVE, "f$i.bin", "peer", "Peer", 10L)
            board.complete(control, "f$i.bin")
        }
        val names = board.transfers.value.map { it.fileName }
        assertEquals(listOf("f3.bin", "f4.bin", "f5.bin"), names)

        board.clearFinished()
        assertTrue(board.transfers.value.isEmpty())
    }

    @Test
    fun terminalTransitionsCarryErrorInfoAndIgnoreDuplicates() = runTest {
        val board = TransferBoard({ 1_000L }, backgroundScope, tickerIntervalMillis = 250)
        val a = board.begin("a", TransferDirection.RECEIVE, "a.bin", "peer", "Peer", 100L)
        board.fail(a, ErrorCode.DESTINATION_UNAVAILABLE, "无法保存文件，请检查存储空间")
        board.complete(a, "late.bin") // ignored, first terminal wins
        val snapshot = board.transfers.value.single()
        assertEquals(TransferPhase.FAILED, snapshot.phase)
        assertEquals(ErrorCode.DESTINATION_UNAVAILABLE, snapshot.errorCode)
        assertEquals("无法保存文件，请检查存储空间", snapshot.userMessage)
        assertNull(snapshot.savedFileName)

        val b = board.begin("b", TransferDirection.SEND, "b.bin", "peer", "Peer", 200L)
        board.cancel(b, "传输已取消")
        assertEquals(TransferPhase.CANCELLED, board.transfers.value.last().phase)
        assertEquals("传输已取消", board.transfers.value.last().userMessage)
    }
}
