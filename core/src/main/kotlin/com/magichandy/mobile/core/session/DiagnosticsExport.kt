// The allowlist follows desktop internal/transport/types.go SafeCommandResult and ADR 0043.
package com.magichandy.mobile.core.session

import com.magichandy.mobile.core.CoreDependencies
import com.magichandy.mobile.core.api.AppState
import com.magichandy.mobile.core.api.DeviceId
import com.magichandy.mobile.core.api.DiagnosticsReport
import com.magichandy.mobile.core.api.StopReceipt
import com.magichandy.mobile.core.motion.EngineState
import com.magichandy.mobile.core.ports.DiagnosticKind
import com.magichandy.mobile.core.ports.Epoch
import java.io.IOException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Collect only typed, redacted receipt evidence. The session dispatcher owns observation. */
internal class DiagnosticsExport(private val d: CoreDependencies) {
    private data class Receipt(
        val epoch: Epoch,
        val header: String,
        val rows: Map<DeviceId, String>,
    )

    private val stops = MutableStateFlow<List<Receipt>>(emptyList())
    private var previous: StopReceipt? = null

    fun observe(epoch: Epoch, receipt: StopReceipt?) {
        if (receipt == null || previous === receipt) return
        previous = receipt
        val header =
            "Stop at " + receipt.at.toEpochMilliseconds() + "  presses=" + receipt.pressCount
        val rows =
            receipt.outcomes.take(64).associate { row ->
                row.device to
                    ("  " +
                        row.family.name +
                        " " +
                        row.connection.name +
                        " " +
                        row.outcome.name +
                        row.cause?.let { " " + it.name }.orEmpty() +
                        row.confirmedIn?.let { " " + it.inWholeMilliseconds + " ms" }.orEmpty())
            }
        stops.update { old ->
            val latest = old.lastOrNull { it.epoch == epoch }
            val snapshot = Receipt(epoch, header, latest?.rows.orEmpty() + rows)
            (old.filterNot { it.epoch == epoch } + snapshot).takeLast(16)
        }
    }

    suspend fun observeFaultArchive(
        engine: StateFlow<EngineState>,
        ui: MutableStateFlow<AppState>,
        record: (DiagnosticKind) -> Unit,
    ) {
        try {
            d.diagnostics.lastFault()?.let { saved ->
                ui.update {
                    if (it.lastMotionFault == null) it.copy(lastMotionFault = saved) else it
                }
            }
        } catch (_: IOException) {
            record(DiagnosticKind.StoreUnavailable)
        }
        engine
            .map { it.fault }
            .filterNotNull()
            .distinctUntilChanged()
            .collect { fault ->
                try {
                    d.diagnostics.saveFault(fault)
                } catch (_: IOException) {
                    record(DiagnosticKind.StoreUnavailable)
                }
            }
    }

    suspend fun report(state: AppState): DiagnosticsReport =
        withContext(d.dispatchers.io) {
            val out = StringBuilder()
            // Every interpolated field is numeric, an enum, or a validated build-time version.
            fun line(value: String) {
                if (out.length + value.length + 1 <= 256 * 1024) out.append(value).append('\n')
            }
            line("MagicHandy diagnostics v1")
            val version =
                d.versionName.takeIf {
                    it == "development" ||
                        it.matches(Regex("""[0-9]{1,8}(\.[0-9]{1,8}){1,3}(-device-test)?"""))
                } ?: "unknown"
            line("App version " + version)
            d.androidApi?.let { line("Android API " + it) }
            line("Run " + state.run.phase.name + "  Autopilot " + state.autopilot.status.name)
            state.lastMotionFault?.let { fault ->
                line(
                    "Last motion fault " +
                        fault.at.toEpochMilliseconds() +
                        " " +
                        fault.kind.name +
                        " " +
                        fault.routes.joinToString { it.name }
                )
                line(
                    "  Stop confirmed=" +
                        fault.confirmed +
                        " unconfirmed=" +
                        fault.unconfirmed +
                        " pending=" +
                        fault.pending
                )
                fault.acceptedTailMillis?.let { line("  Accepted tail (ms) " + it) }
                fault.marginMillis?.let { line("  Previous tail margin (ms) " + it) }
                fault.remainingAtStopMillis?.let { line("  Queued at Stop (ms) " + it) }
                fault.arrivals.takeLast(16).forEach { sample ->
                    line(
                        "  tail_ms=" +
                            sample.tailMillis +
                            " points=" +
                            sample.points +
                            " previous_margin_ms=" +
                            sample.previousMarginMillis +
                            (sample.editAcceptedAfterMillis
                                ?.let {
                                    " edit_accepted_ms=" +
                                        it +
                                        " edit_plays_ms=" +
                                        sample.editPlaysAfterMillis
                                }
                                .orEmpty())
                    )
                }
            }
            val personality = state.settings.persona.personality
            line("Personas " + state.settings.personas.size)
            line(
                "Active wording " +
                    personality.explicitness.name +
                    " " +
                    personality.style.name +
                    " " +
                    personality.replyLength.name
            )
            line("Saved devices " + state.devices.devices.size)
            state.devices.devices.take(128).forEach {
                line("  " + it.family.name + " " + it.connection.name + " " + it.status.name)
            }
            try {
                val j = d.journal.read()
                line(
                    if (j == null) "Run journal clear"
                    else
                        "Run journal armed  intent=" +
                            j.intended.name +
                            "  devices=" +
                            j.devices.size +
                            "  version=" +
                            j.version
                )
            } catch (_: IOException) {
                line("Run journal unavailable")
            }
            line("Recent Stop evidence")
            stops.value.forEach {
                line(it.header)
                it.rows.values.take(64).forEach(::line)
            }
            line("Recent diagnostic events")
            try {
                d.diagnostics.recent(2048).takeLast(2048).forEach {
                    line(it.at.toEpochMilliseconds().toString() + " " + it.kind.name)
                }
            } catch (_: IOException) {
                line("Diagnostic storage unavailable")
            }
            DiagnosticsReport(
                "MagicHandy-diagnostics-" + d.clock.now().toEpochMilliseconds() + ".txt",
                out.toString(),
            )
        }
}
