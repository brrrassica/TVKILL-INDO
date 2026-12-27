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
package tech.alatcerdas.tvkillindo.ui.brandlist

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import tech.alatcerdas.tvkillindo.domain.Brand
import tech.alatcerdas.tvkillindo.domain.IrPattern
import tech.alatcerdas.tvkillindo.domain.selectMutePattern
import tech.alatcerdas.tvkillindo.domain.selectPattern
import tech.alatcerdas.tvkillindo.domain.selectPowerOffPattern
import tech.alatcerdas.tvkillindo.transport.TvTransport

/**
 * Result of attempting a single-brand transmission from the brands screen.
 * The UI maps each outcome to a user-facing message.
 */
sealed interface TransmissionOutcome {
    /** The best pattern was sent over the transport. */
    data object Sent : TransmissionOutcome

    /** The brand exists in the catalog but carries no usable pattern. */
    data object NoPattern : TransmissionOutcome

    /** The transport cannot work on this device (no IR blaster). */
    data object TransportUnavailable : TransmissionOutcome

    /**
     * A transmission is already in progress, so the new burst was not
     * started (issue #58): rapid taps must not interleave IR bursts.
     */
    data object AlreadyRunning : TransmissionOutcome

    /** [TvTransport.send] failed. */
    data class Error(val message: String) : TransmissionOutcome
}

/**
 * A finished-send outcome tagged with a unique id, so the screen can show a
 * snackbar for every tap — including taps whose composing scope was cancelled
 * by a tab switch before the result could be delivered (issue #59). The id
 * makes consecutive identical outcomes re-emit instead of being a no-op.
 */
data class TransmissionOutcomeEvent(val id: Long, val outcome: TransmissionOutcome)

/**
 * Pure, testable glue between the Compose brands screen and a [TvTransport]:
 * picks the best pattern of the requested function (power-off normally, mute
 * only when the experimental `show_mute` setting is on) and hands it to the
 * transport. No Android classes — the screen stays previewable and the logic
 * stays unit-testable.
 */
class BrandTransmissionController(private val transport: TvTransport) {

    // Atomic running gate, matching the universal/repetitive controllers:
    // rapid power/mute taps must not interleave bursts on the IR hardware
    // (issue #58).
    private val running = AtomicBoolean(false)

    private val outcomeCounter = AtomicLong(0L)
    private val _outcomeEvent = MutableStateFlow<TransmissionOutcomeEvent?>(null)

    /**
     * Latest finished-send outcome, published from the send itself (not the
     * caller's coroutine), so a result still reaches the UI when the screen's
     * composition scope was cancelled mid-send by a tab switch (issue #59).
     */
    val outcomeEvent: StateFlow<TransmissionOutcomeEvent?> = _outcomeEvent.asStateFlow()

    /**
     * Marks the outcome event with [id] as shown, so returning to the screen
     * does not repeat an already-displayed snackbar. Ignored when a newer
     * event has replaced it.
     */
    fun consumeOutcome(id: Long) {
        if (_outcomeEvent.value?.id == id) _outcomeEvent.value = null
    }

    private fun publishOutcome(outcome: TransmissionOutcome) {
        _outcomeEvent.value = TransmissionOutcomeEvent(outcomeCounter.incrementAndGet(), outcome)
    }

    fun transmit(brand: Brand): TransmissionOutcome =
        transmitPattern(brand, selectPowerOffPattern(brand))

    /**
     * Experimental mute tap: sends the brand's best MUTE pattern. Callers
     * must gate this behind the `show_mute` setting.
     */
    fun transmitMute(brand: Brand): TransmissionOutcome =
        transmitPattern(brand, selectMutePattern(brand))

    private fun transmitPattern(
        brand: Brand,
        pattern: IrPattern?,
    ): TransmissionOutcome {
        // Acquire the gate before any short-circuit so an in-flight burst is
        // never overlapped, even by a tap on a pattern-less brand. The
        // refused tap is published too, so its "already running" feedback
        // still reaches the screen (issue #58).
        if (!running.compareAndSet(false, true)) {
            return TransmissionOutcome.AlreadyRunning.also(::publishOutcome)
        }
        try {
            // Published while the gate is still held so no later tap can
            // interleave a stale event into the outcome flow.
            return send(pattern).also(::publishOutcome)
        } finally {
            running.set(false)
        }
    }

    private fun send(pattern: IrPattern?): TransmissionOutcome {
        val selected = pattern ?: return TransmissionOutcome.NoPattern
        if (!transport.isAvailable()) return TransmissionOutcome.TransportUnavailable

        return transport.send(selected).fold(
            onSuccess = { TransmissionOutcome.Sent },
            onFailure = { TransmissionOutcome.Error(it.message ?: it.javaClass.simpleName) },
        )
    }
}
