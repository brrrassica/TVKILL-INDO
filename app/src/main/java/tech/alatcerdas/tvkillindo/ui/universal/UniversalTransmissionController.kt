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
package tech.alatcerdas.tvkillindo.ui.universal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import tech.alatcerdas.tvkillindo.domain.Brand
import tech.alatcerdas.tvkillindo.domain.UniversalSequence
import tech.alatcerdas.tvkillindo.domain.UniversalStep
import tech.alatcerdas.tvkillindo.transport.TvTransport

/**
 * Observable snapshot of a universal-mode run so the UI can source
 * `running`/progress from the cached controller instead of composition
 * state — the state then survives recomposition, tab switches and
 * configuration changes (issue #36).
 */
data class UniversalRunState(
    val running: Boolean = false,
    val sent: Int = 0,
    val total: Int = 0,
)

/**
 * A finished-run outcome tagged with a unique id, so the screen can show a
 * snackbar for every run — including runs whose composing scope was cancelled
 * by a tab switch before the result could be delivered (issue #59). The id
 * makes consecutive identical outcomes re-emit instead of being a no-op.
 */
data class UniversalOutcomeEvent(val id: Long, val outcome: UniversalOutcome)

/**
 * Outcome of one universal-mode transmission run from the Compose screen.
 */
sealed interface UniversalOutcome {
    /** The whole sequence was transmitted. */
    data class Completed(val steps: Int) : UniversalOutcome

    /** The catalog produced no eligible patterns (should not happen). */
    data object NoPatterns : UniversalOutcome

    /** The transport cannot work on this device (no IR blaster). */
    data object TransportUnavailable : UniversalOutcome

    /** The user cancelled mid-sequence; [steps] patterns were already sent. */
    data class Cancelled(val steps: Int) : UniversalOutcome

    /**
     * A run is already in progress, so this call did not start a new one
     * (double-start race). Not an error and not a cancellation: the UI stays
     * silent while the first run keeps transmitting (issue #52).
     */
    data object AlreadyRunning : UniversalOutcome

    /** [TvTransport.send] failed on a pattern. */
    data class Error(val message: String, val steps: Int) : UniversalOutcome
}

/**
 * Pure, testable glue between the Compose universal screen and a
 * [TvTransport]: builds the sequence via [UniversalSequence.build], sends each
 * pattern through the transport honoring the inter-pattern delay, and reports
 * cancellation via [isCancelled]. No Android classes — unit-testable.
 *
 * Note: this runs the sequence synchronously; the Compose screen invokes it
 * from a background coroutine and shows progress. Replacing the legacy
 * foreground-service behavior (repetitive mode, widget) is a later M3 slice.
 */
class UniversalTransmissionController(
    private val transport: TvTransport,
    private val isCancelled: () -> Boolean = { false },
) {

    /** Thread-safe cancellation hook, driven by the screen's CANCEL button. */
    private val cancelFlag = AtomicBoolean(false)
    private val running = AtomicBoolean(false)

    /**
     * Worker thread of the current run, so [cancel] can interrupt an
     * in-flight inter-pattern delay instead of waiting it out (issue #56).
     * Null whenever no run is in progress.
     */
    @Volatile private var workerThread: Thread? = null

    private val _runState = MutableStateFlow(UniversalRunState())

    /**
     * Run state observable across recomposition and navigation: the screen
     * collects it so a still-running sequence stays visible after the
     * composable leaves composition or the Activity is recreated (issue #36).
     */
    val runState: StateFlow<UniversalRunState> = _runState.asStateFlow()

    private val outcomeCounter = AtomicLong(0L)
    private val _outcomeEvent = MutableStateFlow<UniversalOutcomeEvent?>(null)

    /**
     * Latest finished-run outcome, published from the run itself (not the
     * caller's coroutine), so a result still reaches the UI when the screen's
     * composition scope was cancelled mid-run by a tab switch (issue #59).
     */
    val outcomeEvent: StateFlow<UniversalOutcomeEvent?> = _outcomeEvent.asStateFlow()

    /**
     * Marks the outcome event with [id] as shown, so returning to the screen
     * does not repeat an already-displayed snackbar. Ignored when a newer
     * event has replaced it.
     */
    fun consumeOutcome(id: Long) {
        if (_outcomeEvent.value?.id == id) _outcomeEvent.value = null
    }

    private fun publishOutcome(outcome: UniversalOutcome) {
        _outcomeEvent.value = UniversalOutcomeEvent(outcomeCounter.incrementAndGet(), outcome)
    }

    /**
     * Requests cancellation of the currently running sequence (if any).
     * Also interrupts the worker thread so an in-flight inter-pattern delay
     * sleep ends immediately instead of elapsing fully before the flag is
     * checked (issue #56); the sleep's [InterruptedException] handler maps
     * the interrupt to `Cancelled`, so the outcome semantics are unchanged.
     */
    fun cancel() {
        cancelFlag.set(true)
        workerThread?.interrupt()
    }

    /**
     * Clears a previous cancellation so the next [transmit]/[transmitMute] call
     * can run. Must be called before starting a new run (and before the UI
     * reports it as running) so a CANCEL that lands in the launch window cannot
     * be overwritten. A still-running sequence keeps its cancel flag so a stale
     * run cannot be revived.
     */
    fun reset() {
        if (!running.get()) cancelFlag.set(false)
    }

    /**
     * @param delayMillis pause between patterns, mirroring the legacy
     *   "delay between patterns" setting.
     */
    fun transmit(
        brands: List<Brand>,
        additionalPatterns: Boolean,
        delayMillis: Long,
        onProgress: (sent: Int, total: Int) -> Unit = { _, _ -> },
    ): UniversalOutcome {
        if (!running.compareAndSet(false, true)) return UniversalOutcome.AlreadyRunning
        // Record the worker so cancel() can interrupt an in-flight delay
        // sleep instead of waiting it out (issue #56), and clear any stray
        // interrupt flag left on this pooled worker thread by an earlier
        // cancellation so it cannot abort this run.
        workerThread = Thread.currentThread()
        Thread.interrupted()
        try {
            val steps = UniversalSequence.build(brands, additionalPatterns)
            _runState.value = UniversalRunState(running = true, sent = 0, total = steps.size)
            // Published while the gate is still held, before the finally
            // releases it, so no later run can interleave a stale event.
            return sendAll(steps, delayMillis, onProgress).also(::publishOutcome)
        } finally {
            workerThread = null
            // Publish idle BEFORE releasing the gate (issue #54): while the
            // gate is still held, no newer run can have taken over _runState,
            // so this write cannot clobber a concurrent run's live state.
            // Releasing the gate first would let run B start and publish
            // running=true between the two writes, and this teardown would
            // then flip the UI to idle while B is still transmitting.
            _runState.value = _runState.value.copy(running = false)
            running.set(false)
        }
    }

    /**
     * Experimental universal mute run: sends one MUTE pattern per brand,
     * mirroring the legacy universal-tab mute button. Cancellation and
     * progress semantics match [transmit].
     */
    fun transmitMute(
        brands: List<Brand>,
        delayMillis: Long,
        onProgress: (sent: Int, total: Int) -> Unit = { _, _ -> },
    ): UniversalOutcome {
        if (!running.compareAndSet(false, true)) return UniversalOutcome.AlreadyRunning
        // Record the worker so cancel() can interrupt an in-flight delay
        // sleep instead of waiting it out (issue #56), and clear any stray
        // interrupt flag left on this pooled worker thread by an earlier
        // cancellation so it cannot abort this run.
        workerThread = Thread.currentThread()
        Thread.interrupted()
        try {
            val steps = UniversalSequence.muteSequence(brands)
            _runState.value = UniversalRunState(running = true, sent = 0, total = steps.size)
            return sendAll(steps, delayMillis, onProgress).also(::publishOutcome)
        } finally {
            workerThread = null
            // Publish idle BEFORE releasing the gate (issue #54): while the
            // gate is still held, no newer run can have taken over _runState,
            // so this write cannot clobber a concurrent run's live state.
            // Releasing the gate first would let run B start and publish
            // running=true between the two writes, and this teardown would
            // then flip the UI to idle while B is still transmitting.
            _runState.value = _runState.value.copy(running = false)
            running.set(false)
        }
    }

    /**
     * Shared send loop for [transmit] and [transmitMute]: short-circuits on
     * an empty sequence or an unavailable transport, then emits each pattern,
     * honouring the cancel gate and the inter-pattern delay.
     */
    private fun sendAll(
        steps: List<UniversalStep>,
        delayMillis: Long,
        onProgress: (sent: Int, total: Int) -> Unit,
    ): UniversalOutcome {
        if (steps.isEmpty()) return UniversalOutcome.NoPatterns
        if (!transport.isAvailable()) return UniversalOutcome.TransportUnavailable

        var sent = 0
        onProgress(0, steps.size)
        for (step in steps) {
            if (cancelFlag.get() || isCancelled()) return UniversalOutcome.Cancelled(sent)
            // An interrupt delivered while the transport is emitting
            // (cancel() racing a blocking send on an interruptible
            // transport) is a cancellation, not a transmission failure.
            try {
                transport.send(step.pattern).fold(
                    onSuccess = {
                        sent++
                        onProgress(sent, steps.size)
                        _runState.value = UniversalRunState(running = true, sent = sent, total = steps.size)
                    },
                    onFailure = { return UniversalOutcome.Error(it.message ?: it.javaClass.simpleName, sent) },
                )
            } catch (_: InterruptedException) {
                // The interrupt was injected by cancel(); the cancel flag
                // already records the cancellation, so consume the
                // interrupt rather than re-set it on the pooled worker
                // thread (a stray flag would break later blocking tasks).
                return UniversalOutcome.Cancelled(sent)
            }
            if (delayMillis > 0) {
                try {
                    Thread.sleep(delayMillis)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return UniversalOutcome.Cancelled(sent)
                }
            }
        }
        return UniversalOutcome.Completed(sent)
    }

}
