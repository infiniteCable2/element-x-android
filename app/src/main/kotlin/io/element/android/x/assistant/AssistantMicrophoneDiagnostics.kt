/*
 * SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
 * Please see LICENSE files in the repository root for full details.
 */

package io.element.android.x.assistant

import android.content.Context
import android.os.SystemClock
import io.element.android.x.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.time.Instant

internal class AssistantMicrophoneDiagnostics(context: Context) {
    private val preferences = context.getSharedPreferences("assistant_microphone_diagnostics", Context.MODE_PRIVATE)
    private val mutableEnabled = MutableStateFlow(preferences.getBoolean("enabled", false))
    private val mutableLastReport = MutableStateFlow(preferences.getString("last_report", null))
    val enabled = mutableEnabled.asStateFlow()
    val lastReport = mutableLastReport.asStateFlow()

    fun setEnabled(value: Boolean) {
        mutableEnabled.value = value
        preferences.edit().putBoolean("enabled", value).apply()
    }

    fun begin(fromWakeWord: Boolean): AssistantMicrophoneDiagnosticAttempt? {
        if (!BuildConfig.HAS_ASSISTANT_MICROPHONE_DIAGNOSTICS || !enabled.value) return null
        return AssistantMicrophoneDiagnosticAttempt(fromWakeWord, Instant.now().toString(), SystemClock.elapsedRealtime())
    }

    fun save(attempt: AssistantMicrophoneDiagnosticAttempt) {
        val report = attempt.finish()
        preferences.edit().putString("last_report", report).apply()
        mutableLastReport.value = report
    }
}

internal class AssistantMicrophoneDiagnosticAttempt(
    fromWakeWord: Boolean,
    utcStart: String,
    private val elapsedStart: Long,
) {
    private val header = "Assistant microphone | $utcStart | trigger=${if (fromWakeWord) "wake_word" else "manual"}"
    private val markers = mutableListOf<String>()
    private val opening = ArrayList<String>(10)
    private val recent = ArrayDeque<String>(120)
    private var omitted = 0
    private var finished = false

    @Synchronized
    fun mark(event: String) {
        if (!finished) markers.add("${SystemClock.elapsedRealtime() - elapsedStart}ms $event")
    }

    @Synchronized
    fun recordWindow(start: Long, counts: String) {
        if (finished) return
        val line = "${start - elapsedStart}ms $counts"
        if (opening.size < 10) {
            opening.add(line)
            return
        }
        if (recent.size == 120) {
            recent.removeFirst()
            omitted++
        }
        recent.addLast(line)
    }

    @Synchronized
    fun finish(): String {
        finished = true
        return buildString {
            appendLine(header)
            markers.forEach { appendLine(it) }
            opening.forEach { appendLine(it) }
            if (omitted > 0) appendLine("Omitted audio windows: $omitted")
            recent.forEach { appendLine(it) }
        }
    }
}
