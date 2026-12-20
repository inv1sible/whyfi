package com.whyfi.app.scan

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs a scan pass's radios at the same time instead of one after another
 * (as Fieldwatch does): a pass takes about as long as its slowest radio
 * (BLE's 6 s window) rather than the sum, so a moving phone covers less
 * ground per pass and the pass's single position fits its observations
 * better.
 *
 * - One radio failing yields an empty list for it; the others carry on.
 * - A radio that never answers (a scan broadcast or modem callback that
 *   never comes) is given up after [timeoutMs] and counts as failed, so it
 *   cannot hold the whole pass — and the Scan/Stop buttons — forever.
 * - Cancellation (the local Stop button) is never swallowed.
 * - Callbacks are serialized, so callers can keep non-thread-safe state
 *   (SurveyTally) as they did when the radios ran in sequence.
 */
internal class RadioRunner(
    private val onActive: (ScanPhase, Boolean) -> Unit,
    private val onResult: (PartialScanResult) -> Unit,
    private val onError: (String, Throwable) -> Unit = { _, _ -> },
) {
    private val callbacks = Mutex()

    fun <T> CoroutineScope.radio(
        enabled: Boolean,
        phase: ScanPhase,
        startDelayMs: Long = 0,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        block: suspend () -> List<T>,
        wrap: (List<T>) -> PartialScanResult,
    ): Deferred<List<T>> {
        if (!enabled) return CompletableDeferred(emptyList())
        return async {
            if (startDelayMs > 0) delay(startDelayMs)
            callbacks.withLock { onActive(phase, true) }
            val result = try {
                withTimeoutOrNull(timeoutMs) { block() }
                    ?: run {
                        onError(phase.name, RadioTimeoutException(phase, timeoutMs))
                        emptyList()
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onError(phase.name, e)
                emptyList()
            }
            callbacks.withLock {
                onActive(phase, false)
                onResult(wrap(result))
            }
            result
        }
    }

    companion object {
        /** Fieldwatch starts BLE 500 ms after Wi-Fi: Wi-Fi, GNSS and BLE
         * starting in the same instant crashed some OEM Bluetooth stacks. */
        const val BLE_STAGGER_MS = 500L

        /** Wi-Fi answers in 2–4 s, BLE and GNSS listen 5–6 s: 30 s is far
         * beyond any healthy radio and still short enough to notice. */
        const val DEFAULT_TIMEOUT_MS = 30_000L
    }
}

/** A radio that did not answer within its time limit. */
class RadioTimeoutException(phase: ScanPhase, timeoutMs: Long) :
    Exception("${phase.name} gave no answer within ${timeoutMs / 1000} s")
