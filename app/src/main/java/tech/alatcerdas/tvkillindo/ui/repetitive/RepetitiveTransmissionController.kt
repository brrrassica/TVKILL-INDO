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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import tech.alatcerdas.tvkillindo.domain.Brand
import tech.alatcerdas.tvkillindo.domain.UniversalSequence
import tech.alatcerdas.tvkillindo.transport.TvTransport

/**
 * Observable snapshot of a repetitive-mode run so the UI can source
 * `running`/round progress from the cached controller instead of composition
 * state — the state then survives recomposition, tab switches and
 * configuration changes (issue #36).
 */
data class RepetitiveRunState(
    val running: Boolean = false,
    val rounds: Int = 0,
)

/**
 * A finished-run outcome tagged with a unique id, so the screen can show a
 * snackbar for every run — including runs whose composing scope was cancelled
 * by a tab switch before the result could be delivered (issue #59). The id
 * makes consecutive identical outcomes re-emit instead of being a no-op.
 */
data class RepetitiveOutcomeEvent(val id: Long, val outcome: RepetitiveOutcome)

/**
 * Outcome of a repetitive-mode run from the Compose screen. Repetitive mode
 * has no natural completion: it always ends stopped, failed or unavailable.
 */
sealed interface RepetitiveOutcome {
    /** The user stopped the mode after [rounds] completed rounds. */
    data class Stopped(val rounds: Int) : RepetitiveOutcome

    /**
     * A loop is already running, so this call did not start a new one
     * (double-start race). Not an error and not a stop: the UI stays silent
     * while the first loop keeps running (issue #52).
     */
    data object AlreadyRunning : RepetitiveOutcome

    /** The selection produced no eligible patterns (should not happen). */
    data object NoPatterns : RepetitiveOutcome

    /** The transport cannot work on this device (no IR blaster). */
    data object TransportUnavailable : RepetitiveOutcome

    /** [TvTransport.send] failed on a pattern. */
    data class Error(val message: String, val rounds: Int) : RepetitiveOutcome
}

/**
 * Pure, testable glue between the Compose repetitive screen and a
 * [TvTransport]: builds the per-round sequence via [UniversalSequence.build]
 * and keeps sending rounds until cancelled. One "round" sends one power-off
 * pattern of every selected brand, mirroring the legacy [tech.alatcerdas.tvkillindo.TransmitService]
 * `forever` loop semantics (including the additional-patterns depth and the
 * inter-pattern delay).
 *
 * No Android classes — the logic stays unit-testable
 * ([tech.alatcerdas.tvkillindo.ui.repetitive.RepetitiveTransmissionControllerTest]).
 *
 * Note: this runs the loop synchronously; the Compose screen invokes it from a
 * background coroutine. Unlike the legacy foreground service, the loop only
 * lives as long as the caller's coroutine — hooking the loop up to
 * [tech.alatcerdas.tvkillindo.TransmitService] for background continuation is
 * a later M3 slice.
 */
class RepetitiveTransmissionController(
    private val transport: TvTransport,
    private val isCancelled: () -> Boolean = { false },
) {

    /** Thread-safe cancellation hook, driven by the screen's STOP button. */
    private val cancelFlag = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    /**
     * Worker thread of the current loop, so [cancel] can interrupt an
     * in-flight inter-pattern delay instead of waiting it out (issue #56).
     * Null whenever no run is in progress.
     */
    @Volatile private var workerThread: Thread? = null

    private val _runState = MutableStateFlow(RepetitiveRunState())

    /**
     * Run state observable across recomposition and navigation: the screen
     * collects it so a still-running transmission stays visible after the
     * composable leaves composition or the Activity is recreated (issue #36).
     */
    val runState: StateFlow<RepetitiveRunState> = _runState.asStateFlow()

    private val outcomeCounter = AtomicLong(0L)
    private val _outcomeEvent = MutableStateFlow<RepetitiveOutcomeEvent?>(null)

    /**
     * Latest finished-run outcome, published from the loop itself (not the
     * caller's coroutine), so a result still reaches the UI when the screen's
     * composition scope was cancelled mid-run by a tab switch (issue #59).
     */
    val outcomeEvent: StateFlow<RepetitiveOutcomeEvent?> = _outcomeEvent.asStateFlow()

    /**
     * Marks the outcome event with [id] as shown, so returning to the screen
     * does not repeat an already-displayed snackbar. Ignored when a newer
     * event has replaced it.
     */
    fun consumeOutcome(id: Long) {
        if (_outcomeEvent.value?.id == id) _outcomeEvent.value = null
    }

    private fun publishOutcome(outcome: RepetitiveOutcome) {
        _outcomeEvent.value = RepetitiveOutcomeEvent(outcomeCounter.incrementAndGet(), outcome)
    }

    /**
     * Requests cancellation of the currently running loop (if any). Also
     * interrupts the worker thread so an in-flight inter-pattern delay sleep
     * ends immediately instead of elapsing fully before the flag is checked
     * (issue #56); the sleep's [InterruptedException] handler maps the
     * interrupt to `Stopped`, so the outcome semantics are unchanged.
     */
    fun cancel() {
        cancelFlag.set(true)
        workerThread?.interrupt()
    }

    /**
     * Clears a previous cancellation so the next [transmit] call can run. Must be
     * called before starting a new run (and before the UI reports it as running)
     * so a STOP press that lands in the launch window cannot be overwritten. A
     * still-running loop keeps its cancel flag so a stale loop cannot be revived.
     */
    fun reset() {
        if (!running.get()) cancelFlag.set(false)
    }

    /**
     * Sends rounds until cancelled. [onRound] is invoked with the completed
     * round count after every round, so the UI can show progress.
     */
    fun transmit(
        brands: List<Brand>,
        additionalPatterns: Boolean,
        delayMillis: Long,
        onRound: (rounds: Int) -> Unit = {},
    ): RepetitiveOutcome {
        if (!running.compareAndSet(false, true)) return RepetitiveOutcome.AlreadyRunning
        // Record the worker so cancel() can interrupt an in-flight delay
        // sleep instead of waiting it out (issue #56), and clear any stray
        // interrupt flag left on this pooled worker thread by an earlier
        // cancellation so it cannot abort this loop.
        workerThread = Thread.currentThread()
        Thread.interrupted()
        try {
            _runState.value = RepetitiveRunState(running = true, rounds = 0)
            // Published while the gate is still held, before the finally
            // releases it, so no later run can interleave a stale event.
            return runLoop(brands, additionalPatterns, delayMillis, onRound)
                .also(::publishOutcome)
        } finally {
            workerThread = null
            // Publish idle BEFORE releasing the gate (issue #54): while the
            // gate is still held, no newer run can have taken over _runState,
            // so this write cannot clobber a concurrent run's live state.
            // Releasing the gate first would let run B start and publish
            // running=true between the two writes, and this teardown would
            // then flip the UI to idle while B is still looping.
            _runState.value = _runState.value.copy(running = false)
            running.set(false)
        }
    }

    private fun runLoop(
        brands: List<Brand>,
        additionalPatterns: Boolean,
        delayMillis: Long,
        onRound: (rounds: Int) -> Unit,
    ): RepetitiveOutcome {
        val steps = UniversalSequence.build(brands, additionalPatterns)
        if (steps.isEmpty()) return RepetitiveOutcome.NoPatterns
        if (!transport.isAvailable()) return RepetitiveOutcome.TransportUnavailable

        var rounds = 0
        while (true) {
            for (step in steps) {
                if (cancelFlag.get() || isCancelled()) return RepetitiveOutcome.Stopped(rounds)
                // An interrupt delivered while the transport is emitting
                // (cancel() racing a blocking send on an interruptible
                // transport) is a cancellation, not a transmission failure.
                try {
                    transport.send(step.pattern).fold(
                        onSuccess = {},
                        onFailure = {
                            return RepetitiveOutcome.Error(
                                it.message ?: it.javaClass.simpleName,
                                rounds,
                            )
                        },
                    )
                } catch (_: InterruptedException) {
                    // The interrupt was injected by cancel(); the cancel
                    // flag already records the cancellation, so consume
                    // the interrupt rather than re-set it on the pooled
                    // worker thread (a stray flag would break later
                    // blocking tasks).
                    return RepetitiveOutcome.Stopped(rounds)
                }
                if (delayMillis > 0) {
                    try {
                        Thread.sleep(delayMillis)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return RepetitiveOutcome.Stopped(rounds)
                    }
                }
            }
            rounds++
            onRound(rounds)
            _runState.value = RepetitiveRunState(running = true, rounds = rounds)
        }
    }
}
