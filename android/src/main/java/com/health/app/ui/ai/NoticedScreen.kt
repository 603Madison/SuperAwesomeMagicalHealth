package com.health.app.ui.ai

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ThumbDown
import androidx.compose.material.icons.rounded.ThumbUp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.AiFixKind
import com.health.api.AiInsight
import com.health.api.AiInsightAction
import com.health.api.AiInsightFeedback
import com.health.api.AiInsightKind
import com.health.api.AiInsightSettings
import com.health.api.AiInsights
import com.health.api.Module
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.aiInsightAct
import com.health.app.net.aiInsights
import com.health.app.net.aiInsightsRun
import com.health.app.net.aiInsightsSeen
import com.health.app.net.aiStatus
import com.health.app.net.deleteSleepEntry
import com.health.app.net.deleteWorkoutEntry
import com.health.app.net.saveAiInsightSettings
import com.health.app.ui.care.CareFormat
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.AppCard
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.LabeledSwitch
import com.health.app.ui.components.Loading
import com.health.app.ui.components.appContainer
import com.health.app.ui.theme.AppTheme
import com.health.app.ui.today.InsightLinks
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.ZoneId

/*
 * Body › What your assistant noticed: notes the assistant wrote from a short summary of the
 * person's own data (every few hours, only when they turned it on), and the app's own checks on
 * their data (no AI, nothing leaves the server). A fix is always asked first, through what the app
 * already does (deleting an entry made by hand); nothing changes on its own. Never while viewing a
 * share. The web's is pages/Noticed.tsx.
 */

data class NoticedState(
    val data: AiInsights? = null,
    val loading: Boolean = true,
    val error: String? = null,
    val looking: Boolean = false,
    val showAway: Boolean = false,
    /** Whether the admin lets people turn notes on (false: only the app's own checks). */
    val notesAllowed: Boolean = true,
)

class NoticedViewModel(private val c: Container) : ViewModel() {
    private val _state = MutableStateFlow(NoticedState(data = c.insights.value))
    val state: StateFlow<NoticedState> = _state.asStateFlow()

    fun load() {
        _state.update { it.copy(loading = it.data == null, error = null) }
        viewModelScope.launch {
            try {
                val data = c.api.aiInsights()
                loaded(data)
                _state.update { it.copy(loading = false) }
                // Opening the page counts as having seen what's on it: Right now moves on, and the notifications go.
                if (data.insights.isNotEmpty()) {
                    attempt { c.api.aiInsightsSeen() }
                    c.insightNotices.cancelAll(data.insights.map { it.id })
                    c.dataChanged()
                }
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = AiText.error(e)) }
            }
        }
        viewModelScope.launch {
            attempt { c.api.aiStatus() }.onSuccess { s -> _state.update { it.copy(notesAllowed = s.insightsAllowed) } }
        }
    }

    private fun loaded(data: AiInsights) {
        _state.update { it.copy(data = data) }
        c.insightsLoaded(data)
    }

    fun save(settings: AiInsightSettings) = viewModelScope.launch {
        attempt { c.api.saveAiInsightSettings(settings) }
            .onSuccess { saved ->
                _state.value.data?.let { loaded(it.copy(settings = saved)) }
                // Turning one on (or off) changes what's there: look again.
                load()
            }
            .onFailure { c.tell(AiText.error(it)) }
    }

    fun lookNow() {
        if (_state.value.looking) return
        _state.update { it.copy(looking = true) }
        viewModelScope.launch {
            attempt { c.api.aiInsightsRun() }
                .onSuccess { loaded(it); c.tell("Looked again") }
                .onFailure { c.tell(AiText.error(it)) }
            _state.update { it.copy(looking = false) }
        }
    }

    fun showAway(on: Boolean) = _state.update { it.copy(showAway = on) }

    fun act(id: String, action: AiInsightAction) = viewModelScope.launch {
        attempt { c.api.aiInsightAct(id, action) }
            .onSuccess { next -> replace(next) }
            .onFailure { c.tell(AiText.error(it)) }
    }

    private fun replace(next: AiInsight) {
        val data = _state.value.data ?: return
        loaded(data.copy(insights = data.insights.map { if (it.id == next.id) next else it }))
    }

    /** A data check's fix, once the person said yes: through the endpoint that already does it, then marked fixed. */
    fun fix(insight: AiInsight) = viewModelScope.launch {
        val fix = insight.fix ?: return@launch
        val ref = fix.ref ?: return@launch
        attempt {
            when (fix.kind) {
                AiFixKind.DELETE_MEASUREMENT -> c.api.deleteMeasurement(ref.toLong())
                AiFixKind.DELETE_SLEEP -> c.api.deleteSleepEntry(ref)
                AiFixKind.DELETE_WORKOUT -> c.api.deleteWorkoutEntry(ref)
                AiFixKind.OPEN -> Unit
            }
            c.api.aiInsightAct(insight.id, AiInsightAction(feedback = AiInsightFeedback.FIXED))
        }
            .onSuccess { replace(it); c.dataChanged(); c.tell("Done") }
            .onFailure { c.tell(AiText.error(it)) }
    }
}

/** What the page can do, as callbacks (so it can be drawn with sample data). */
class NoticedActions(
    val back: () -> Unit = {},
    val open: (String) -> Unit = {},
    val save: (AiInsightSettings) -> Unit = {},
    val lookNow: () -> Unit = {},
    val showAway: (Boolean) -> Unit = {},
    val act: (String, AiInsightAction) -> Unit = { _, _ -> },
    val fix: (AiInsight) -> Unit = {},
    val retry: () -> Unit = {},
)

@Composable
fun NoticedRoute(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val c = appContainer()
    val vm = viewModel { NoticedViewModel(c) }
    val state by vm.state.collectAsState()
    val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) { vm.load() }
    if (LocalReadOnly.current) {
        Column(Modifier.fillMaxSize()) {
            BackBar(onBack, Noticed.TITLE)
            EmptyState(Icons.Rounded.Lock, "Only for your own data", "Go back to your own data to see what your assistant noticed.")
        }
        return
    }
    NoticedScreen(
        state, c.zone(), c.modules(),
        NoticedActions(
            back = onBack, open = onOpen,
            save = { s ->
                if (s.notify && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !c.reminders.canNotify()) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
                vm.save(s)
            },
            lookNow = vm::lookNow, showAway = vm::showAway, act = { id, a -> vm.act(id, a) }, fix = { vm.fix(it) }, retry = vm::load,
        ),
    )
}

@Composable
fun NoticedScreen(state: NoticedState, zone: ZoneId, modules: Set<Module>, actions: NoticedActions) {
    val data = state.data
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        val on = data != null && (data.settings.enabled || data.settings.dataChecks)
        BackBar(actions.back, Noticed.TITLE, subtitle = data?.let(Noticed::line)) {
            if (on) {
                if (state.looking) CircularProgressIndicator(Modifier.padding(12.dp).size(22.dp), strokeWidth = 2.dp)
                else IconButton(onClick = actions.lookNow) { Icon(Icons.Rounded.Refresh, "Look now") }
            }
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                data == null && state.loading -> Loading()
                data == null -> ErrorCard(state.error ?: "Couldn't load this.", actionLabel = "Try again", onAction = actions.retry)
                else -> {
                    Settings(data, state.notesAllowed, zone, actions)
                    val list = Noticed.shown(data.insights, state.showAway)
                    if (on && list.isEmpty()) {
                        EmptyState(Icons.Rounded.CheckCircle, "Nothing to show", "Nothing new yet. It looks again every few hours.")
                    }
                    list.forEach { NoticedCard(it, zone, modules, actions) }
                    val away = data.insights.count { it.dismissedAt != null }
                    if (away > 0) {
                        TextButton(onClick = { actions.showAway(!state.showAway) }) {
                            Text(if (state.showAway) "Hide those put away" else "Show $away put away")
                        }
                    }
                    Hint(Noticed.DISCLAIMER, Modifier.padding(horizontal = 4.dp))
                }
            }
        }
    }
}

@Composable
private fun Settings(data: AiInsights, notesAllowed: Boolean, zone: ZoneId, actions: NoticedActions) {
    val s = data.settings
    InfoCard("What it does", icon = Icons.Rounded.Tune) {
        LabeledSwitch(
            "Notes from your assistant", s.enabled, { actions.save(s.copy(enabled = it)) },
            subtitle = if (!notesAllowed) "Your server's admin has turned these off." else Noticed.NOTES_HELP,
            enabled = notesAllowed || s.enabled,
        )
        LabeledSwitch("Check my data for gaps and slips", s.dataChecks, { actions.save(s.copy(dataChecks = it)) }, subtitle = Noticed.CHECKS_HELP)
        if (s.enabled || s.dataChecks) {
            LabeledSwitch("Tell me on this phone", s.notify, { actions.save(s.copy(notify = it)) }, subtitle = Noticed.NOTIFY_HELP)
        }
        if (s.enabled) Noticed.where(data).takeIf { it.isNotEmpty() }?.let { Hint(it, Modifier.padding(top = 4.dp)) }
        if (s.enabled) data.waiting?.takeIf { it.isNotBlank() }?.let {
            Text(it, style = MaterialTheme.typography.bodyMedium, color = AppTheme.status.warn, modifier = Modifier.padding(top = 4.dp))
        }
        data.lastRunAt?.let { Hint("Last looked ${CareFormat.dayTime(it, zone)}.", Modifier.padding(top = 4.dp)) }
    }
}

/** One note: what it is, who wrote it, a fix where there is one, and whether it helped. */
@Composable
private fun NoticedCard(insight: AiInsight, zone: ZoneId, modules: Set<Module>, actions: NoticedActions) {
    var confirming by remember { mutableStateOf(false) }
    val away = insight.dismissedAt != null
    val fix = insight.fix
    AppCard(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (insight.kind == AiInsightKind.DATA) Icons.Rounded.Build else Icons.Rounded.AutoAwesome, null,
                Modifier.size(18.dp), tint = if (insight.kind == AiInsightKind.DATA) AppTheme.status.warn else MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.size(8.dp))
            Text(
                Noticed.kindLabel(insight.kind) + (insight.module?.let { " · ${it.label}" } ?: ""),
                style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f),
            )
            if (!away) IconButton(onClick = { actions.act(insight.id, AiInsightAction(dismiss = true)) }) { Icon(Icons.Rounded.Close, "Put away") }
        }
        Text(insight.title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.semantics { heading() })
        if (insight.body.isNotBlank()) Text(insight.body, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp))
        Hint("${Noticed.byline(insight)} · ${CareFormat.dayTime(insight.createdAt, zone)}", Modifier.padding(top = 6.dp))
        val page = fix?.page?.takeIf { fix.kind == AiFixKind.OPEN } ?: insight.page.takeIf { fix == null }
        val route = page?.let { InsightLinks.target(it, modules).route }
        if (Noticed.changes(insight) || route != null || insight.kind != AiInsightKind.DATA) {
            HorizontalDivider(Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (Noticed.changes(insight)) {
                    FilledTonalButton(onClick = { confirming = true }) { Text(fix!!.label) }
                } else if (route != null) {
                    FilledTonalButton(onClick = { actions.open(route) }) { Text(fix?.label ?: "Open") }
                }
                Spacer(Modifier.weight(1f))
                if (insight.kind != AiInsightKind.DATA) {
                    IconToggleButton(
                        checked = insight.feedback == AiInsightFeedback.HELPFUL,
                        onCheckedChange = { actions.act(insight.id, AiInsightAction(feedback = AiInsightFeedback.HELPFUL)) },
                    ) { Icon(Icons.Rounded.ThumbUp, "Helpful", tint = if (insight.feedback == AiInsightFeedback.HELPFUL) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
                    IconToggleButton(
                        checked = insight.feedback == AiInsightFeedback.NOT_HELPFUL,
                        onCheckedChange = { actions.act(insight.id, AiInsightAction(feedback = AiInsightFeedback.NOT_HELPFUL, dismiss = true)) },
                    ) { Icon(Icons.Rounded.ThumbDown, "Not helpful", tint = if (insight.feedback == AiInsightFeedback.NOT_HELPFUL) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
    if (confirming && fix != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(fix.label) },
            text = { Text(fix.confirm ?: "This can't be undone.") },
            confirmButton = { TextButton(onClick = { confirming = false; actions.fix(insight) }) { Text(fix.label) } },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Keep it") } },
        )
    }
}
