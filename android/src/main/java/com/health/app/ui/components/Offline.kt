package com.health.app.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CloudOff
import androidx.compose.material.icons.rounded.SatelliteAlt
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.health.api.TimelineItem
import com.health.app.net.LowData
import com.health.app.net.NetState
import com.health.app.net.Traffic
import com.health.app.sync.QueuedLog
import com.health.app.ui.Format
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** The words and the merging behind the offline notes, apart from drawing them (tested). */
object OfflineText {
    /** "Offline · as of 2:14 PM" (today), "Offline · as of Tue 2:14 PM" (an earlier day). */
    fun asOf(savedAt: Long, zone: ZoneId, today: LocalDate = LocalDate.now(zone)): String {
        val day = Instant.ofEpochMilli(savedAt).atZone(zone).toLocalDate()
        val time = Format.timeOfDay(savedAt, zone)
        val whenText = if (day == today) time else "${day.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.getDefault())} $time"
        return "Offline · as of $whenText"
    }

    /** The second line: what still works. */
    const val LOGGING_WORKS = "What you log is kept on this phone and sent when you're back."

    /** Today's mark on something logged and not sent yet. */
    const val WAITING = "Waiting to send"

    /** The id prefix of a waiting item in Today's day. */
    const val WAITING_ID = "waiting:"

    fun isWaiting(item: TimelineItem): Boolean = item.id.startsWith(WAITING_ID)

    /** Logged on the whole day rather than at a moment (a check-in, a habit, the cycle's day). */
    private fun allDay(log: QueuedLog): Boolean =
        log.path.startsWith("/api/checkins/") || log.path.startsWith("/api/habits/") || log.path.startsWith("/api/cycle/days/")

    /** [log] as a row in Today's day, marked as waiting. */
    fun item(log: QueuedLog): TimelineItem = TimelineItem(
        id = WAITING_ID + log.id, kind = log.kind, at = log.at, allDay = allDay(log), title = log.title,
        detail = listOfNotNull(log.detail, WAITING).joinToString(" · "),
    )

    /**
     * The day's items with what's waiting for [date] in place: timed ones by time (newest first,
     * as the server sends them), then the day's untimed ones.
     */
    fun withWaiting(items: List<TimelineItem>, waiting: List<QueuedLog>, date: String): List<TimelineItem> {
        val mine = waiting.filter { it.date == date }.map(::item)
        if (mine.isEmpty()) return items
        val (untimed, timed) = (items + mine).partition { it.allDay }
        return timed.sortedByDescending { it.at } + untimed
    }
}

/** A small, calm line at the top of a page showing kept copies: "Offline · as of 2:14 PM". */
@Composable
fun OfflineNote(asOf: Long, zone: ZoneId, modifier: Modifier = Modifier, logging: Boolean = true, today: LocalDate = LocalDate.now(zone)) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CloudOff, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Column {
                Text(OfflineText.asOf(asOf, zone, today), style = MaterialTheme.typography.labelLarge)
                if (logging) Text(OfflineText.LOGGING_WORKS, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/**
 * Low-data mode's note on something that waits ([what]): what it is, and "Do it anyway" where
 * the person may want it now ([onAnyway]).
 */
@Composable
fun LowDataNote(what: Traffic, state: NetState, modifier: Modifier = Modifier, onAnyway: (() -> Unit)? = null) {
    Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.SatelliteAlt, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            Text(LowData.deferredNote(what, state), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            if (onAnyway != null) TextButton(onClick = onAnyway) { Text("Do it anyway") }
        }
    }
}

/** You's card while low-data mode is on: "Low-data mode (satellite)", and what still goes. */
@Composable
fun LowDataCard(state: NetState, modifier: Modifier = Modifier) {
    val title = state.note ?: return
    AppCard(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.SatelliteAlt, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = MaterialTheme.typography.titleSmall)
                LowData.youLine(state)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}
