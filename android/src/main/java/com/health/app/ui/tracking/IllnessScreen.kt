@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.health.app.ui.tracking

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Insights
import androidx.compose.material.icons.rounded.MonitorHeart
import androidx.compose.material.icons.rounded.Phone
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.ShowChart
import androidx.compose.material.icons.rounded.Thermostat
import androidx.compose.material.icons.rounded.TrendingUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.IllnessCheckIn
import com.health.api.IllnessEpisode
import com.health.api.IllnessLike
import com.health.api.IllnessOnset
import com.health.api.IllnessOverview
import com.health.api.IllnessPast
import com.health.api.IllnessStart
import com.health.api.IllnessSymptom
import com.health.api.IllnessTest
import com.health.api.IllnessTestKind
import com.health.api.IllnessTestResult
import com.health.api.IllnessView
import com.health.api.Module
import com.health.api.Units
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.addIllnessTest
import com.health.app.net.deleteIllness
import com.health.app.net.deleteIllnessCheckIn
import com.health.app.net.deleteIllnessTest
import com.health.app.net.endIllness
import com.health.app.net.illness
import com.health.app.net.illnessEpisode
import com.health.app.net.saveIllnessCheckIn
import com.health.app.net.startIllness
import com.health.app.net.updateIllness
import com.health.app.ui.Format
import com.health.app.ui.care.DatePickDialog
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.care.TimePickDialog
import com.health.app.ui.components.BarChart
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.LineChart
import com.health.app.ui.components.Loading
import com.health.app.ui.components.Pill
import com.health.app.ui.components.ScreenTitle
import com.health.app.ui.components.Stat
import com.health.app.ui.components.appContainer
import com.health.app.ui.log.NumberField
import com.health.app.ui.modules.ArrangeAction
import com.health.app.ui.modules.ChipPicker
import com.health.app.ui.modules.FeatureScreens
import com.health.app.ui.modules.Sections
import com.health.app.ui.modules.arrangedIn
import com.health.app.ui.theme.AppTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/*
 * Feeling ill: a cold, flu or COVID, from when it began to feeling better (Care › Symptoms). The
 * server works out which it looks most like, the stage, the trend and what often comes next
 * (insights/Illness.kt); this says it plainly, and always says when to get help. Never a
 * diagnosis: only a test can tell COVID and flu apart. The same page as the web's.
 */

data class IllnessState(
    val overview: IllnessOverview? = null,
    /** The one shown: the one going on, or one from before (opened by its id). */
    val view: IllnessView? = null,
    val loading: Boolean = true,
    val error: String? = null,
) {
    val past: List<IllnessPast> get() = overview?.past.orEmpty()
}

class IllnessViewModel(private val c: Container, private val id: String?) : ViewModel() {
    private val _state = MutableStateFlow(IllnessState())
    val state: StateFlow<IllnessState> = _state.asStateFlow()

    init {
        load()
        viewModelScope.launch { c.revision.drop(1).collect { load(quiet = true) } }
    }

    fun load(quiet: Boolean = false) {
        _state.update { it.copy(loading = !quiet || it.view == null && it.overview == null, error = null) }
        viewModelScope.launch {
            try {
                if (id != null) {
                    val view = c.ui.illnessEpisode(id)
                    _state.update { it.copy(view = view, loading = false) }
                } else {
                    val overview = c.ui.illness()
                    _state.update { it.copy(overview = overview, view = overview.open, loading = false) }
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = e.message ?: "Couldn't load this just now") }
            }
        }
    }

    private fun act(message: String?, block: suspend () -> Unit) = viewModelScope.launch {
        attempt { block() }
            .onSuccess { message?.let(c::tell); c.dataChanged() }
            .onFailure { c.tell(it.message ?: "That didn't work") }
    }

    fun start(s: IllnessStart) = act("Started. Rest up, and check in each day.") { c.ui.startIllness(s) }
    fun checkIn(episodeId: String, ci: IllnessCheckIn) = act("Checked in") { c.ui.saveIllnessCheckIn(episodeId, ci) }
    fun deleteCheckIn(episodeId: String, id: String) = act("Check-in deleted") { c.ui.deleteIllnessCheckIn(episodeId, id) }
    fun addTest(episodeId: String, t: IllnessTest) = act("Test added") { c.ui.addIllnessTest(episodeId, t) }
    fun deleteTest(episodeId: String, id: String) = act("Test deleted") { c.ui.deleteIllnessTest(episodeId, id) }
    fun update(e: IllnessEpisode) = act("Saved") { c.ui.updateIllness(e) }
    fun end(id: String, at: Long) = act("Glad you're feeling better. It's kept in your history.") { c.ui.endIllness(id, at) }
    fun delete(id: String, then: () -> Unit) = act("Deleted") { c.ui.deleteIllness(id); then() }
}

class IllnessActions(
    val back: () -> Unit = {},
    val open: (String) -> Unit = {},
    val retry: () -> Unit = {},
    val start: (IllnessStart) -> Unit = {},
    val checkIn: (String, IllnessCheckIn) -> Unit = { _, _ -> },
    val deleteCheckIn: (String, String) -> Unit = { _, _ -> },
    val addTest: (String, IllnessTest) -> Unit = { _, _ -> },
    val deleteTest: (String, String) -> Unit = { _, _ -> },
    val update: (IllnessEpisode) -> Unit = {},
    val end: (String, Long) -> Unit = { _, _ -> },
    val delete: (String) -> Unit = {},
)

@Composable
fun IllnessRoute(id: String?, checkIn: Boolean, start: Long?, onBack: () -> Unit, onOpen: (String) -> Unit) {
    val c = appContainer()
    val vm = viewModel(key = "illness:${id.orEmpty()}") { IllnessViewModel(c, id) }
    val state by vm.state.collectAsState()
    val units = c.settings.collectAsState().value.units
    val actions = IllnessActions(
        back = onBack, open = onOpen, retry = { vm.load() }, start = vm::start, checkIn = vm::checkIn, deleteCheckIn = vm::deleteCheckIn,
        addTest = vm::addTest, deleteTest = vm::deleteTest, update = vm::update, end = vm::end, delete = { vm.delete(it, onBack) },
    )
    val medications = Module.MEDICATIONS in com.health.app.ui.care.shownModules()
    IllnessScreen(state, c.zone(), units, actions, ask = if (id == null && (checkIn || start != null)) Ask(start) else null, medications = medications)
}

/** What the page was opened to do: today's check-in (or starting one, with none going on), from [start] where an alert said. */
data class Ask(val start: Long?)

private sealed interface Sheet {
    data class Start(val onset: Long) : Sheet
    data class CheckIn(val initial: IllnessCheckIn) : Sheet
    data object Test : Sheet
    data object Edit : Sheet
    data object End : Sheet
}

@Composable
fun IllnessScreen(
    state: IllnessState,
    zone: ZoneId,
    units: Units,
    actions: IllnessActions,
    now: Long = System.currentTimeMillis(),
    ask: Ask? = null,
    /** Whether Medications is on: the check-in says medicines go there. */
    medications: Boolean = false,
) {
    val readOnly = LocalReadOnly.current
    val view = state.view
    val fahrenheit = units == Units.IMPERIAL
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.overview, ask) {
        if (ask == null || asked || readOnly || state.overview == null) return@LaunchedEffect
        asked = true
        val open = state.overview.open?.takeIf { it.episode.end == null }
        sheet = if (open != null) Sheet.CheckIn(IllnessText.startFrom(open.checkIns.lastOrNull(), System.currentTimeMillis())) else Sheet.Start(ask.start ?: System.currentTimeMillis())
    }
    val ongoing = view != null && view.episode.end == null
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        ScreenTitle(IllnessText.TITLE, view?.line ?: "A cold, flu or COVID, day by day") {
            if (view != null) ArrangeAction(FeatureScreens.ILLNESS, IllnessText.TITLE, IllnessText.SECTIONS)
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                state.loading && view == null && state.overview == null -> Loading()
                state.error != null && view == null -> ErrorCard(state.error, actionLabel = "Try again", onAction = actions.retry)
                view == null -> {
                    InfoCard(null) {
                        EmptyState(
                            Icons.Rounded.Thermostat, "Not feeling well?",
                            "Track a cold, flu or COVID day by day: what you feel, any tests, and what helps. You'll see which it looks most like, where it usually is by now, and when people tend to feel better.",
                        ) {
                            if (!readOnly) Button(onClick = { sheet = Sheet.Start(System.currentTimeMillis()) }) { Text("I'm feeling ill") }
                        }
                    }
                    if (state.past.isNotEmpty()) PastCard(state.past, zone, actions.open)
                }
                else -> {
                    view.course.callDoctor?.let { CallDoctor(it) }
                    HelpCard(view)
                    Sections(arrangedIn(FeatureScreens.ILLNESS, IllnessText.SECTIONS)) { id ->
                        when (id) {
                            "now" -> NowCard(view, zone, now, readOnly, ongoing,
                                onCheckIn = { sheet = Sheet.CheckIn(IllnessText.startFrom(view.checkIns.lastOrNull(), System.currentTimeMillis())) },
                                onEdit = { sheet = Sheet.Edit }, onEnd = { sheet = Sheet.End },
                                onReopen = { actions.update(view.episode.copy(end = null)) }, onDelete = { view.episode.id?.let(actions.delete) })
                            "picture" -> PictureCard(view)
                            "next" -> NextCard(view, ongoing)
                            "chart" -> if (view.days.isNotEmpty()) ChartCard(view, fahrenheit)
                            "tests" -> TestsCard(view, zone, now, readOnly, onAdd = { sheet = Sheet.Test }, onDelete = { t -> actions.deleteTest(view.episode.id!!, t) })
                            "checkins" -> CheckInsCard(view, zone, now, fahrenheit, readOnly, onOpen = { sheet = Sheet.CheckIn(it) })
                            "helps" -> HelpsCard(view)
                            "devices" -> if (view.signs.isNotEmpty()) InfoCard("What your devices noticed", icon = Icons.Rounded.MonitorHeart) { Bullets(view.signs) }
                            "past" -> if (state.past.isNotEmpty() && view.episode.end == null) PastCard(state.past, zone, actions.open)
                        }
                    }
                }
            }
        }
    }
    when (val s = sheet) {
        is Sheet.Start -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
            IllnessStartForm(s.onset, zone, fahrenheit, onSave = { actions.start(it); sheet = null }, medications = medications)
        }
        is Sheet.CheckIn -> if (view != null) ModalBottomSheet(onDismissRequest = { sheet = null }) {
            IllnessCheckInForm(
                s.initial, view.course.day, fahrenheit,
                onSave = { actions.checkIn(view.episode.id!!, it); sheet = null },
                onDelete = s.initial.id?.let { id -> { actions.deleteCheckIn(view.episode.id!!, id); sheet = null } },
                medications = medications,
            )
        }
        Sheet.Test -> if (view != null) TestDialog(view.episode.onset, zone, now, onDismiss = { sheet = null }) { actions.addTest(view.episode.id!!, it); sheet = null }
        Sheet.Edit -> if (view != null) EditDialog(view.episode, zone, onDismiss = { sheet = null }) { actions.update(it); sheet = null }
        Sheet.End -> if (view != null) EndDialog(view.episode.onset, zone, onDismiss = { sheet = null }) { at -> actions.end(view.episode.id!!, at); sheet = null }
        null -> {}
    }
}

// ---------------------------------------------------------------- The cards

@Composable
private fun CallDoctor(text: String) {
    Surface(color = AppTheme.status.warn.copy(alpha = 0.16f), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(14.dp)) {
            Icon(Icons.Rounded.Phone, null, tint = AppTheme.status.warn, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Worth a call to your doctor", style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(4.dp))
                Text(text, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** When to get help: always on the page, never arranged away. */
@Composable
private fun HelpCard(view: IllnessView) {
    val h = view.help
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("When to get help", style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        h.earlyCall?.let { early ->
            Surface(color = MaterialTheme.colorScheme.primaryContainer, contentColor = MaterialTheme.colorScheme.onPrimaryContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Text(early, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    if (h.earlyReasons.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text("Why: ${h.earlyReasons.joinToString(", ")}.", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.padding(14.dp)) {
                Icon(Icons.Rounded.Phone, null, modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(12.dp))
                Column {
                    Text(h.emergencyTitle, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                    Spacer(Modifier.height(4.dp))
                    Bullets(h.emergency, MaterialTheme.colorScheme.onErrorContainer)
                }
            }
        }
        Surface(color = AppTheme.status.warn.copy(alpha = 0.12f), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp)) {
                Text(h.doctorTitle, style = MaterialTheme.typography.titleSmall, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(4.dp))
                Bullets(h.doctor)
            }
        }
    }
}

@Composable
private fun Bullets(lines: List<String>, color: Color = MaterialTheme.colorScheme.onSurface) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        lines.forEach { line ->
            Row {
                Text("•", style = MaterialTheme.typography.bodyMedium, color = color)
                Spacer(Modifier.width(8.dp))
                Text(line, style = MaterialTheme.typography.bodyMedium, color = color)
            }
        }
    }
}

@Composable
private fun NowCard(
    view: IllnessView, zone: ZoneId, now: Long, readOnly: Boolean, ongoing: Boolean,
    onCheckIn: () -> Unit, onEdit: () -> Unit, onEnd: () -> Unit, onReopen: () -> Unit, onDelete: () -> Unit,
) {
    val c = view.course
    val p = view.picture
    var menu by remember { mutableStateOf(false) }
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    InfoCard(
        if (ongoing) "Day ${c.day}" else "Felt ill for ${c.day} ${if (c.day == 1) "day" else "days"}", icon = Icons.Rounded.TrendingUp,
        trailing = if (readOnly) null else ({
            androidx.compose.foundation.layout.Box {
                TextButton(onClick = { menu = true }) { Text("More") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Change when it began") }, onClick = { menu = false; onEdit() })
                    if (ongoing) DropdownMenuItem(text = { Text("I feel better") }, onClick = { menu = false; onEnd() })
                    else DropdownMenuItem(text = { Text("Not over yet") }, onClick = { menu = false; onReopen() })
                    DropdownMenuItem(text = { Text("Delete", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; onDelete() })
                }
            }
        }),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Stat(p.mostLike?.let(IllnessText::like) ?: "Too early", "most like", Modifier.weight(1f))
            Stat(IllnessText.trendWord(c.trend), "trend", Modifier.weight(1f))
            if (c.feverDays > 0) Stat("${c.feverDays}", if (c.feverDays == 1) "fever day" else "fever days", Modifier.weight(1f))
        }
        if (!p.tested && p.alsoPossible.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("${p.alsoPossible.joinToString(" or ") { it.label }} also possible", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.height(10.dp))
        Text(c.stage, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        c.betterBy?.let {
            Spacer(Modifier.height(4.dp))
            Text(it, style = MaterialTheme.typography.bodyMedium)
        }
        if (c.trend == com.health.api.IllnessTrend.UNKNOWN) {
            Spacer(Modifier.height(4.dp))
            Hint(c.trendText)
        }
        Spacer(Modifier.height(10.dp))
        when {
            ongoing && !view.checkedInToday && !readOnly -> Button(onClick = onCheckIn) { Text("How are you feeling today?") }
            ongoing && !readOnly -> Row(verticalAlignment = Alignment.CenterVertically) {
                Hint("Checked in today. Check in again any time things change.", Modifier.weight(1f))
                TextButton(onClick = onCheckIn) { Text("Check in") }
            }
            !ongoing -> view.episode.end?.let { end ->
                Hint("Felt better ${Format.day(Instant.ofEpochMilli(end).atZone(zone).toLocalDate(), today).lowercase()}.")
            }
        }
    }
}

@Composable
private fun likeColor(l: IllnessLike): Color = when (l) {
    IllnessLike.COLD -> AppTheme.chart.c2
    IllnessLike.FLU -> AppTheme.chart.c3
    IllnessLike.COVID -> AppTheme.chart.c1
}

@Composable
private fun PictureCard(view: IllnessView) {
    val p = view.picture
    InfoCard(p.headline, icon = Icons.Rounded.Insights) {
        if (p.reasons.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                p.reasons.forEach { r ->
                    Row(verticalAlignment = Alignment.Top) {
                        Pill(r.like.label, likeColor(r.like))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            r.text, style = MaterialTheme.typography.bodyMedium,
                            color = if (r.supports) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        p.testAdvice?.let {
            Surface(color = MaterialTheme.colorScheme.primary.copy(alpha = 0.09f), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
                Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(10.dp))
            }
            Spacer(Modifier.height(8.dp))
        }
        Hint("${p.onlyATest} This is a guide from public-health advice, not a diagnosis.")
    }
}

@Composable
private fun NextCard(view: IllnessView, ongoing: Boolean) {
    val c = view.course
    InfoCard("What often comes next", icon = Icons.Rounded.CalendarMonth) {
        if (c.next.isEmpty()) Hint("Check in a few times to see what's next.") else Bullets(c.next)
        if (ongoing) {
            Spacer(Modifier.height(10.dp))
            Text("Being around others", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(2.dp))
            Text(c.aroundOthers, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun ChartCard(view: IllnessView, fahrenheit: Boolean) {
    InfoCard("Day by day", icon = Icons.Rounded.ShowChart) {
        val loads = view.days.map { it.load?.toDouble() }
        if (loads.any { it != null }) {
            Text("How unwell, from your check-ins", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            BarChart(loads, color = AppTheme.chart.c3, height = 96.dp, highlightLast = true, modifier = Modifier.semantics { contentDescription = "How unwell each day, from your check-ins" })
            DayLabels(view.days.size)
        } else Hint("Your check-ins will show here, day by day.")
        val temps = view.days.map { d -> d.temperatureC?.let { if (fahrenheit) it * 1.8 + 32 else it } }
        if (temps.any { it != null }) {
            Spacer(Modifier.height(12.dp))
            Text("Temperature (dotted: ${IllnessText.temperature(38.0, fahrenheit)}, where a fever starts)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            LineChart(temps, color = AppTheme.chart.c1, height = 80.dp, goal = if (fahrenheit) 100.4 else 38.0, modifier = Modifier.semantics { contentDescription = "Temperature each day" })
            DayLabels(view.days.size)
        }
        val hearts = view.days.map { it.restingHr }
        if (hearts.any { it != null }) {
            Spacer(Modifier.height(12.dp))
            Text("Resting heart rate" + (view.usual?.restingHr?.let { " (dotted: your usual, ${it.toInt()} bpm)" } ?: ""), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            LineChart(hearts, color = AppTheme.chart.c2, height = 80.dp, goal = view.usual?.restingHr, modifier = Modifier.semantics { contentDescription = "Resting heart rate each day" })
            DayLabels(view.days.size)
        }
    }
}

@Composable
private fun DayLabels(days: Int) {
    Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
        Text("Day 1", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.weight(1f))
        if (days > 1) Text("Day $days", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TestsCard(view: IllnessView, zone: ZoneId, now: Long, readOnly: Boolean, onAdd: () -> Unit, onDelete: (String) -> Unit) {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    InfoCard("Tests", icon = Icons.Rounded.Science, trailing = if (readOnly) null else ({ TextButton(onClick = onAdd) { Text("Add a test") } })) {
        val tests = view.episode.tests.sortedByDescending { it.at }
        if (tests.isEmpty()) Hint("No tests yet. A COVID or flu test is the only way to tell them apart.")
        tests.forEach { t ->
            var menu by remember(t.id) { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.kind.label, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        "${Format.day(Instant.ofEpochMilli(t.at).atZone(zone).toLocalDate(), today)}, ${Format.timeOfDay(t.at, zone)}",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Pill(t.result.label, if (t.result == IllnessTestResult.POSITIVE) AppTheme.status.warn else AppTheme.status.good)
                if (!readOnly && t.id != null) androidx.compose.foundation.layout.Box {
                    TextButton(onClick = { menu = true }) { Text("More") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Delete", color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; onDelete(t.id!!) })
                    }
                }
            }
        }
    }
}

@Composable
private fun CheckInsCard(view: IllnessView, zone: ZoneId, now: Long, fahrenheit: Boolean, readOnly: Boolean, onOpen: (IllnessCheckIn) -> Unit) {
    val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    InfoCard("Check-ins", icon = Icons.Rounded.Checklist) {
        val list = view.checkIns.sortedByDescending { it.at }.take(30)
        if (list.isEmpty()) Hint("None yet.")
        list.forEach { ci ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = !readOnly) { onOpen(ci) }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(IllnessText.symptomWords(ci), style = MaterialTheme.typography.bodyLarge)
                    val detail = listOfNotNull(
                        "${Format.day(Instant.ofEpochMilli(ci.at).atZone(zone).toLocalDate(), today)}, ${Format.timeOfDay(ci.at, zone)}",
                        ci.feeling?.let { IllnessText.FEELINGS.getOrNull(it - 1)?.lowercase() },
                        ci.temperatureC?.let { IllnessText.temperature(it, fahrenheit) },
                        ci.helps.takeIf { it.isNotEmpty() }?.let { "helped: ${it.joinToString(", ")}" },
                        ci.note,
                    ).joinToString(" · ")
                    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Pill("${IllnessText.load(ci)}", AppTheme.chart.c3)
            }
        }
    }
}

@Composable
private fun HelpsCard(view: IllnessView) {
    val helped = IllnessText.helped(view.checkIns)
    if (helped.isEmpty() && view.medicines.isEmpty()) return
    InfoCard("What helps", icon = Icons.Rounded.Favorite) {
        if (helped.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                helped.forEach { (h, n) -> Pill("$h · $n", MaterialTheme.colorScheme.primary) }
            }
        }
        if (view.medicines.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text("From Medications", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(4.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                view.medicines.forEach { Pill(it, AppTheme.chart.c2) }
            }
        }
    }
}

@Composable
private fun PastCard(past: List<IllnessPast>, zone: ZoneId, open: (String) -> Unit) {
    InfoCard("Before", icon = Icons.Rounded.History) {
        past.forEach { x ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { open(IllnessText.pastRoute(x.id)) }.padding(vertical = 8.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        x.mostLike?.let { if (x.tested) "${it.label}, from a test" else "Most like ${it.name1}" } ?: IllnessText.TITLE,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    Text(
                        "${Format.shortDay(Instant.ofEpochMilli(x.onset).atZone(zone).toLocalDate())} · ${x.days} ${if (x.days == 1) "day" else "days"}" + (if (x.end == null) " · not marked better" else ""),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Forms

/** The symptoms as chips: each tap goes a little, quite bad, very bad, then off. */
@Composable
private fun SymptomChips(symptoms: Map<String, Int>, onChange: (Map<String, Int>) -> Unit) {
    Text("What you feel", style = MaterialTheme.typography.titleSmall)
    Hint("Tap again for worse; a fourth tap takes it off.")
    Spacer(Modifier.height(4.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        IllnessSymptom.entries.forEach { s ->
            val level = symptoms[s.name] ?: 0
            val word = IllnessSymptom.LEVELS.getOrNull(level - 1)?.lowercase()
            FilterChip(
                selected = level > 0,
                onClick = { onChange(IllnessText.tapped(symptoms, s)) },
                label = { Text(if (word != null) "${s.label} · $word" else s.label) },
                modifier = Modifier.semantics { contentDescription = "${s.label}: ${word ?: "not there"}" },
            )
        }
    }
}

/** What's asked at each check-in (and when starting one). */
@Composable
private fun CheckInFields(c: IllnessCheckIn, fahrenheit: Boolean, medications: Boolean, temp: String, onTemp: (String) -> Unit, onChange: (IllnessCheckIn) -> Unit) {
    SymptomChips(c.symptoms) { onChange(c.copy(symptoms = it)) }
    if ((c.symptoms[IllnessSymptom.SHORT_OF_BREATH.name] ?: 0) >= 2) {
        Surface(color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
            Text(IllnessText.BREATHING, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(10.dp))
        }
    }
    Text("Anything else", style = MaterialTheme.typography.titleSmall)
    ChipPicker(emptyList(), c.other.toSet(), { onChange(c.copy(other = it.toList())) }, addLabel = "e.g. earache")
    Text("Overall", style = MaterialTheme.typography.titleSmall)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        IllnessText.FEELINGS.forEachIndexed { i, f ->
            FilterChip(selected = c.feeling == i + 1, onClick = { onChange(c.copy(feeling = if (c.feeling == i + 1) null else i + 1)) }, label = { Text(f) })
        }
    }
    NumberField(
        temp, onTemp, "Temperature", suffix = if (fahrenheit) "°F" else "°C",
        supporting = if (temp.isNotBlank() && IllnessText.toCelsius(temp, fahrenheit) == null) "That doesn't look like a body temperature" else "Optional: a thermometer's own readings come in by themselves",
    )
    Text("What helped", style = MaterialTheme.typography.titleSmall)
    ChipPicker(IllnessCheckIn.HELPS, c.helps.toSet(), { onChange(c.copy(helps = it.toList())) })
    if (medications) Hint("Took a medicine? Log it in Medications and it shows here too.")
    OutlinedTextField(c.note.orEmpty(), { onChange(c.copy(note = it.ifBlank { null })) }, label = { Text("Note") }, modifier = Modifier.fillMaxWidth())
}

@Composable
fun IllnessCheckInForm(
    initial: IllnessCheckIn, day: Int, fahrenheit: Boolean, onSave: (IllnessCheckIn) -> Unit, onDelete: (() -> Unit)? = null, medications: Boolean = false,
) {
    var c by remember { mutableStateOf(initial) }
    var temp by remember { mutableStateOf(initial.temperatureC?.let { Format.upTo2(if (fahrenheit) it * 1.8 + 32 else it) }.orEmpty()) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (initial.id != null) "Edit check-in" else "How are you feeling?", style = MaterialTheme.typography.titleLarge)
        if (initial.id == null) Hint("Day $day. Yesterday's symptoms are filled in: change what's different.")
        CheckInFields(c, fahrenheit, medications, temp, { temp = it }) { c = it }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { onSave(c.copy(temperatureC = IllnessText.toCelsius(temp, fahrenheit))) }) { Text("Save") }
            onDelete?.let { OutlinedButton(onClick = it) { Text("Delete") } }
        }
    }
}

@Composable
fun IllnessStartForm(onset: Long, zone: ZoneId, fahrenheit: Boolean, onSave: (IllnessStart) -> Unit, medications: Boolean = false) {
    var at by remember { mutableStateOf(onset) }
    var kind by remember { mutableStateOf<IllnessOnset?>(null) }
    var exposure by remember { mutableStateOf(emptyList<IllnessLike>()) }
    var c by remember { mutableStateOf(IllnessCheckIn(System.currentTimeMillis())) }
    var temp by remember { mutableStateOf("") }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("I'm feeling ill", style = MaterialTheme.typography.titleLarge)
        Hint("A few things to start with; all of it can change later.")
        WhenRow("When it began", at, zone) { at = it }
        Text("How it began", style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            IllnessOnset.entries.forEach { o -> FilterChip(selected = kind == o, onClick = { kind = if (kind == o) null else o }, label = { Text(o.label) }) }
        }
        Text("Someone you've been around had", style = MaterialTheme.typography.titleSmall)
        Hint("Only if a test or a doctor said so.")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            IllnessLike.entries.forEach { l -> FilterChip(selected = l in exposure, onClick = { exposure = if (l in exposure) exposure - l else exposure + l }, label = { Text(l.label) }) }
        }
        CheckInFields(c, fahrenheit, medications, temp, { temp = it }) { c = it }
        Button(onClick = {
            val any = c.symptoms.isNotEmpty() || c.other.isNotEmpty() || c.feeling != null || temp.isNotBlank()
            onSave(IllnessStart(at, kind, exposure, if (any) c.copy(at = System.currentTimeMillis(), temperatureC = IllnessText.toCelsius(temp, fahrenheit)) else null))
        }) { Text("Start") }
    }
}

/** A day and a time, each a tap to change. */
@Composable
private fun WhenRow(label: String, at: Long, zone: ZoneId, min: Long? = null, onChange: (Long) -> Unit) {
    var picking by remember { mutableStateOf(0) }
    val time = Instant.ofEpochMilli(at).atZone(zone)
    val today = LocalDate.now(zone)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        TextButton(onClick = { picking = 1 }) { Text(Format.day(time.toLocalDate(), today)) }
        TextButton(onClick = { picking = 2 }) { Text(Format.timeOfDay(at, zone)) }
    }
    fun clamp(ms: Long) = ms.coerceAtMost(System.currentTimeMillis()).let { v -> min?.let { v.coerceAtLeast(it) } ?: v }
    if (picking == 1) DatePickDialog(time.toLocalDate(), onDismiss = { picking = 0 }) { d -> picking = 0; onChange(clamp(d.atTime(time.toLocalTime()).atZone(zone).toInstant().toEpochMilli())) }
    if (picking == 2) TimePickDialog(time.toLocalTime(), label, onDismiss = { picking = 0 }) { t -> picking = 0; onChange(clamp(time.toLocalDate().atTime(t).atZone(zone).toInstant().toEpochMilli())) }
}

@Composable
private fun TestDialog(onset: Long, zone: ZoneId, now: Long, onDismiss: () -> Unit, onSave: (IllnessTest) -> Unit) {
    var kind by remember { mutableStateOf(IllnessTestKind.COVID_HOME) }
    var result by remember { mutableStateOf<IllnessTestResult?>(null) }
    var at by remember { mutableStateOf(now) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add a test") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IllnessTestKind.entries.forEach { k -> FilterChip(selected = kind == k, onClick = { kind = k }, label = { Text(k.label) }) }
                }
                Text("Result", style = MaterialTheme.typography.titleSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IllnessTestResult.entries.forEach { r -> FilterChip(selected = result == r, onClick = { result = r }, label = { Text(r.label) }) }
                }
                WhenRow("When", at, zone, min = onset) { at = it }
                if (kind == IllnessTestKind.COVID_HOME && result == IllnessTestResult.NEGATIVE) Hint(IllnessText.RETEST)
            }
        },
        confirmButton = { TextButton(enabled = result != null, onClick = { result?.let { onSave(IllnessTest(at, kind, it)) } }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun EditDialog(episode: IllnessEpisode, zone: ZoneId, onDismiss: () -> Unit, onSave: (IllnessEpisode) -> Unit) {
    var e by remember { mutableStateOf(episode) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("When it began") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WhenRow("Symptoms began", e.onset, zone) { e = e.copy(onset = it) }
                Text("How it began", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IllnessOnset.entries.forEach { o -> FilterChip(selected = e.onsetKind == o, onClick = { e = e.copy(onsetKind = if (e.onsetKind == o) null else o) }, label = { Text(o.label) }) }
                }
                Text("Someone you've been around had", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    IllnessLike.entries.forEach { l ->
                        FilterChip(selected = l in e.exposure, onClick = { e = e.copy(exposure = if (l in e.exposure) e.exposure - l else e.exposure + l) }, label = { Text(l.label) })
                    }
                }
                e.end?.let { end -> WhenRow("Felt better", end, zone, min = e.onset) { e = e.copy(end = it) } }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(e) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun EndDialog(onset: Long, zone: ZoneId, onDismiss: () -> Unit, onSave: (Long) -> Unit) {
    var at by remember { mutableStateOf(System.currentTimeMillis()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("I feel better") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Glad to hear it. A cough or tiredness can hang on for a while after the rest clears; that's common.")
                WhenRow("Since", at, zone, min = onset) { at = it }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(at) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
