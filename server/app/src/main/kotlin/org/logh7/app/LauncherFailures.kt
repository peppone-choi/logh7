package org.logh7.app

import java.util.concurrent.atomic.AtomicLong

/**
 * Patch failures that players' launchers chose to report (launcher.ini report_failures), counted since start and
 * exported by the ops /metrics for LOGH7LauncherPatchFailuresHigh. Nothing is stored, and the sender is not
 * authenticated, so the metric names are fixed here. Author: Peppone Choi (peppone-choi).
 */
internal class LauncherFailures {
    /** The codes launcher/src/report.rs sends. */
    enum class Stage { DOWNLOAD, APPLY, REVERT }

    private val counts = Stage.entries.associateWith { AtomicLong() }

    fun count(stage: Stage) { counts.getValue(stage).incrementAndGet() }

    /** Metric name (without the logh7_ prefix) to value, like GatewayCounters. */
    fun snapshot(): Map<String, Long> =
        counts.entries.associate { (stage, count) -> "launcher_patch_${stage.name.lowercase()}_failed_total" to count.get() }

    companion object {
        /** All players share one limit, so a flood costs at most this many counts a minute. */
        const val MAX_PER_MINUTE = 60
        /** "stage=download&version=" and a version of 32 characters fit; web/app/api/launcher-failure uses the same limit. */
        const val MAX_FORM = 128
        private val VERSION = Regex("[0-9A-Za-z.-]{1,32}")

        fun stage(code: String) = Stage.entries.firstOrNull { it.name.lowercase() == code }
        fun validVersion(version: String) = VERSION.matches(version)
    }
}
