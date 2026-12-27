/*
 * Copyright (C) 2026 TVKILL-INDO contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package tech.alatcerdas.tvkillindo.ui.repetitive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tech.alatcerdas.tvkillindo.domain.Brand
import tech.alatcerdas.tvkillindo.domain.IrPattern
import tech.alatcerdas.tvkillindo.domain.IrPattern.Confidence
import tech.alatcerdas.tvkillindo.domain.IrPattern.PatternFunction
import tech.alatcerdas.tvkillindo.transport.TvTransport
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class RepetitiveTransmissionControllerTest {

    private fun powerOff(periods: IntArray = intArrayOf(1, 1, 10, 10)) = IrPattern(
        carrierHz = 38000,
        periods = periods,
        function = PatternFunction.POWER_OFF,
        sourceUrl = "https://example.com",
        license = "GPL-3.0-or-later",
        confidence = Confidence.IMPORTED,
    )

    private fun mute() = IrPattern(
        carrierHz = 38000,
        periods = intArrayOf(1, 1, 10, 10),
        function = PatternFunction.MUTE,
        sourceUrl = "https://example.com",
        license = "GPL-3.0-or-later",
    )

    private fun brand(id: String, vararg patterns: IrPattern) = Brand(
        id = id,
        displayName = id.replaceFirstChar { it.uppercase() },
        patterns = patterns.toList(),
    )

    private class FakeTransport(
        private val available: Boolean = true,
        private val failureOn: IrPattern? = null,
    ) : TvTransport {
        val sent = mutableListOf<IrPattern>()

        override val id: String = "fake"
        override val displayName: String = "Fake"

        override fun isAvailable(): Boolean = available

        override fun send(pattern: IrPattern): Result<Unit> =
            if (pattern == failureOn) {
                Result.failure(IllegalStateException("boom"))
            } else {
                sent += pattern
                Result.success(Unit)
            }
    }

    @Test
    fun cancelStopsAfterTheRoundInProgress() {
        val transport = FakeTransport()
        val controller = RepetitiveTransmissionController(transport) {
            // cancel after the first full round has completed
            transport.sent.size >= 2
        }

        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff()), brand("sony", powerOff())),
            additionalPatterns = false,
            delayMillis = 0,
        )

        assertEquals(RepetitiveOutcome.Stopped(1), outcome)
        assertEquals(2, transport.sent.size)
    }

    @Test
    fun explicitCancelHookStopsTheLoop() {
        val sendStarted = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val transport = object : TvTransport {
            val sent = mutableListOf<IrPattern>()
            override val id: String = "fake"
            override val displayName: String = "Fake"
            override fun isAvailable(): Boolean = true
            override fun send(pattern: IrPattern): Result<Unit> {
                sent += pattern
                sendStarted.countDown()
                allowReturn.await(5, TimeUnit.SECONDS)
                return Result.success(Unit)
            }
        }
        val controller = RepetitiveTransmissionController(transport)
        val rounds = mutableListOf<Int>()

        Thread {
            assertTrue(sendStarted.await(5, TimeUnit.SECONDS))
            controller.cancel()
            allowReturn.countDown()
        }.start()

        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff()), brand("sony", powerOff())),
            additionalPatterns = false,
            delayMillis = 0,
            onRound = { rounds += it },
        )

        assertTrue(outcome is RepetitiveOutcome.Stopped)
        assertEquals(1, transport.sent.size)
        assertTrue(rounds.isEmpty())
    }

    @Test
    fun runStateIsObservableDuringAndAfterRun() {
        val sendStarted = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val transport = object : TvTransport {
            val sent = mutableListOf<IrPattern>()
            override val id: String = "fake"
            override val displayName: String = "Fake"
            override fun isAvailable(): Boolean = true
            override fun send(pattern: IrPattern): Result<Unit> {
                sent += pattern
                sendStarted.countDown()
                allowReturn.await(5, TimeUnit.SECONDS)
                return Result.success(Unit)
            }
        }
        val controller = RepetitiveTransmissionController(transport)

        val worker = Thread {
            controller.transmit(
                listOf(brand("samsung", powerOff()), brand("sony", powerOff())),
                additionalPatterns = false,
                delayMillis = 0,
            )
        }
        worker.start()

        // Mid-run: the UI must see running=true even from another "screen".
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS))
        val midRun = controller.runState.value
        assertTrue(midRun.running)

        controller.cancel()
        allowReturn.countDown()
        worker.join(5000)

        val afterRun = controller.runState.value
        assertFalse(afterRun.running)
        assertEquals(midRun.rounds, afterRun.rounds)
    }

    @Test
    fun secondTransmitWhileLoopRunningReturnsAlreadyRunning() {
        // issue #52: the double-start loser must not report Stopped(0)
        // while the first loop is still running.
        val sendStarted = CountDownLatch(1)
        val allowReturn = CountDownLatch(1)
        val transport = object : TvTransport {
            val sent = mutableListOf<IrPattern>()
            override val id: String = "fake"
            override val displayName: String = "Fake"
            override fun isAvailable(): Boolean = true
            override fun send(pattern: IrPattern): Result<Unit> {
                sent += pattern
                sendStarted.countDown()
                allowReturn.await(5, TimeUnit.SECONDS)
                return Result.success(Unit)
            }
        }
        val controller = RepetitiveTransmissionController(transport)

        val worker = Thread {
            controller.transmit(
                listOf(brand("samsung", powerOff())),
                additionalPatterns = false,
                delayMillis = 0,
            )
        }
        worker.start()
        assertTrue(sendStarted.await(5, TimeUnit.SECONDS))

        assertEquals(
            RepetitiveOutcome.AlreadyRunning,
            controller.transmit(
                listOf(brand("sony", powerOff())),
                additionalPatterns = false,
                delayMillis = 0,
            ),
        )
        assertEquals(1, transport.sent.size)

        controller.cancel()
        allowReturn.countDown()
        worker.join(5000)
    }

    @Test
    fun runStateStartsIdle() {
        val controller = RepetitiveTransmissionController(FakeTransport())

        assertEquals(RepetitiveRunState(running = false, rounds = 0), controller.runState.value)
    }

    @Test
    fun outcomeEventsArePublishedWithUniqueIdsAndConsumable() {
        val transport = FakeTransport()
        val controller = RepetitiveTransmissionController(transport) { transport.sent.size >= 1 }

        val first = controller.transmit(listOf(brand("samsung", powerOff())), false, 0)
        val firstEvent = controller.outcomeEvent.value
        assertEquals(RepetitiveOutcome.Stopped(1), first)
        assertEquals(1L, firstEvent?.id)
        assertEquals(first, firstEvent?.outcome)

        val second = controller.transmit(listOf(brand("sony", powerOff())), false, 0)
        val secondEvent = controller.outcomeEvent.value
        // The cancel hook is still satisfied, so the second run stops
        // immediately — but it still publishes its own uniquely-tagged event.
        assertEquals(RepetitiveOutcome.Stopped(0), second)
        assertEquals(2L, secondEvent?.id)
        assertEquals(second, secondEvent?.outcome)

        // Consuming a stale id is a no-op; consuming the latest clears it,
        // so returning to the screen does not repeat the snackbar.
        controller.consumeOutcome(firstEvent!!.id)
        assertEquals(secondEvent, controller.outcomeEvent.value)
        controller.consumeOutcome(secondEvent!!.id)
        assertEquals(null, controller.outcomeEvent.value)
    }

    @Test
    fun unavailableTransportShortCircuits() {
        val transport = FakeTransport(available = false)
        val controller = RepetitiveTransmissionController(transport)

        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff())),
            additionalPatterns = false,
            delayMillis = 0,
        )

        assertEquals(RepetitiveOutcome.TransportUnavailable, outcome)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun transportFailureMidRoundReportsErrorWithRoundCount() {
        val failurePattern = powerOff(periods = intArrayOf(9, 9, 9, 9))
        val transport = FakeTransport(failureOn = failurePattern)
        val controller = RepetitiveTransmissionController(transport)

        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff()), brand("sony", failurePattern)),
            additionalPatterns = false,
            delayMillis = 0,
        )

        assertTrue(outcome is RepetitiveOutcome.Error)
        assertEquals("boom", (outcome as RepetitiveOutcome.Error).message)
        assertEquals(0, outcome.rounds)
    }

    @Test
    fun emptySelectionYieldsNoPatterns() {
        val transport = FakeTransport()
        val controller = RepetitiveTransmissionController(transport)

        val outcome = controller.transmit(
            emptyList(),
            additionalPatterns = true,
            delayMillis = 0,
        )

        assertEquals(RepetitiveOutcome.NoPatterns, outcome)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun mutePatternsAreNeverSent() {
        val transport = FakeTransport()
        val controller = RepetitiveTransmissionController(transport)

        // single-brand selection with only a mute pattern
        val outcome = controller.transmit(
            listOf(brand("samsung", mute())),
            additionalPatterns = false,
            delayMillis = 0,
        )

        assertEquals(RepetitiveOutcome.NoPatterns, outcome)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun cancelBeforeTransmitIsHonored() {
        val transport = FakeTransport()
        val controller = RepetitiveTransmissionController(transport)
        controller.cancel()

        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff())),
            additionalPatterns = false,
            delayMillis = 0,
        )

        assertEquals(RepetitiveOutcome.Stopped(0), outcome)
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun cancelInterruptsInterPatternDelayInsteadOfWaitingItOut() {
        // issue #56: cancel() must interrupt the worker's delay sleep so the
        // loop reports Stopped promptly instead of after the full delay.
        val firstSendStarted = CountDownLatch(1)
        val transport = object : TvTransport {
            val sent = mutableListOf<IrPattern>()
            override val id: String = "fake"
            override val displayName: String = "Fake"
            override fun isAvailable(): Boolean = true
            override fun send(pattern: IrPattern): Result<Unit> {
                sent += pattern
                firstSendStarted.countDown()
                return Result.success(Unit)
            }
        }
        val controller = RepetitiveTransmissionController(transport)
        val canceller = Thread {
            assertTrue(firstSendStarted.await(5, TimeUnit.SECONDS))
            controller.cancel()
        }
        canceller.start()

        val startNanos = System.nanoTime()
        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff()), brand("sony", powerOff())),
            additionalPatterns = false,
            delayMillis = 60_000,
        )
        val elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000
        canceller.join(5000)

        assertTrue(outcome is RepetitiveOutcome.Stopped)
        assertEquals(1, transport.sent.size)
        assertTrue("cancel took ${elapsedMillis}ms", elapsedMillis < 10_000)
    }

    @Test
    fun resetClearsPreviousCancel() {
        val transport = FakeTransport()
        val controller = RepetitiveTransmissionController(transport) {
            transport.sent.size >= 1
        }
        controller.cancel()
        controller.reset()

        val outcome = controller.transmit(
            listOf(brand("samsung", powerOff())),
            additionalPatterns = false,
            delayMillis = 0,
        )

        assertEquals(RepetitiveOutcome.Stopped(1), outcome)
        assertEquals(1, transport.sent.size)
    }
}
