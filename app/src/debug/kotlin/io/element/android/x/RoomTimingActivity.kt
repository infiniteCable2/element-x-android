// SPDX-License-Identifier: AGPL-3.0-only OR LicenseRef-Element-Commercial.
package io.element.android.x

import android.app.Activity
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import io.element.android.libraries.matrix.api.room.RoomOpenTrace

/** Local diagnostic controls. Never consumes external intents or exports measurements. */
class RoomTimingActivity : Activity() {
    private lateinit var report: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (resources.displayMetrics.density * 24).toInt()
            setPadding(pad, pad * 2, pad, pad * 2)
        }
        val german = resources.configuration.locales[0].language == "de"
        column.addView(TextView(this).apply {
            textSize = 20f
            text = if (german) "Chatöffnung · nächste Messung" else "Open chat · next sample"
        })
        column.addView(RadioGroup(this).apply {
            RoomOpenTrace.Mode.entries.forEach { option ->
                addView(RadioButton(context).apply {
                    text = when (option) {
                        RoomOpenTrace.Mode.NORMAL -> if (german) "Alle Funktionen" else "All features"
                        RoomOpenTrace.Mode.NO_LIST_ACTIVITY -> if (german) "Ohne Listenstatus" else "No activity in list"
                        RoomOpenTrace.Mode.NO_LIVE -> if (german) "Ohne Live-Anzeige" else "No live activity"
                        RoomOpenTrace.Mode.NO_HISTORY -> if (german) "Ohne Aktivitätsverlauf" else "No activity history"
                    }
                    isChecked = RoomOpenTrace.mode == option
                    setOnClickListener { RoomOpenTrace.scenario.value = option }
                })
            }
        })
        column.addView(TextView(this).apply {
            textSize = 18f
            text = if (german) "Letzte Messung · Zeit ab Antippen" else "Last sample · time since tap"
            setPadding(0, 40, 0, 12)
        })
        report = TextView(this).apply {
            textSize = 15f
            setLineSpacing(6f, 1.1f)
        }
        column.addView(report)
        setContentView(ScrollView(this).apply { addView(column) })
    }

    override fun onResume() {
        super.onResume()
        report.text = RoomOpenTrace.report()
    }
}
