@file:OptIn(ExperimentalLayoutApi::class)

package com.health.app.ui.claims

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Badge
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Medication
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.Payments
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.RequestQuote
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.Claim
import com.health.api.ClaimStatus
import com.health.api.ClaimsSummary
import com.health.api.CoverageSummary
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.claim
import com.health.app.net.claims
import com.health.app.net.claimsSummary
import com.health.app.net.dismissClaim
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.BigFigure
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.Loading
import com.health.app.ui.components.Pill
import com.health.app.ui.components.appContainer
import com.health.app.ui.modules.ArrangeAction
import com.health.app.ui.modules.FeatureScreens
import com.health.app.ui.modules.Sections
import com.health.app.ui.modules.arrangedIn
import com.health.app.ui.records.RecordsLogic
import com.health.app.ui.theme.AppTheme
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.ZoneId

/*
 * Care › Claims: this year at a glance, the plan, and every claim (All, Denied, Pending), each
 * opening to what it cost, why it wasn't paid, what the person can do, its lines, the prescription,
 * the insurer's notes and its claim number. Only ever the person's own; never while viewing a share.
 */

data class ClaimsState(
    val summary: ClaimsSummary? = null,
    val claims: List<Claim>? = null,
    val loading: Boolean = true,
    val error: String? = null,
)

class ClaimsActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val open: (Claim) -> Unit = {},
    /** Medical records, where the insurer is connected. */
    val records: () -> Unit = {},
)

class ClaimsViewModel(private val c: Container) : ViewModel() {
    private val _state = MutableStateFlow(ClaimsState())
    val state: StateFlow<ClaimsState> = _state.asStateFlow()

    fun load() {
        if (c.viewing.value != null) return _state.update { it.copy(loading = false) }
        _state.update { it.copy(loading = it.claims == null, error = null) }
        viewModelScope.launch {
            val summary = async { attempt { c.api.claimsSummary() }.getOrNull() }
            val list = async { attempt { c.api.claims() } }
            val claims = list.await()
            val s = summary.await()
            s?.let(c::claimsLoaded)
            _state.update {
                it.copy(
                    summary = s ?: it.summary, claims = claims.getOrNull() ?: it.claims, loading = false,
                    error = claims.exceptionOrNull()?.message?.takeIf { _ -> it.claims == null },
                )
            }
        }
    }
}

@Composable
fun ClaimsRoute(onBack: () -> Unit, onOpen: (String) -> Unit) {
    val c = appContainer()
    val vm = viewModel { ClaimsViewModel(c) }
    val state by vm.state.collectAsState()
    val revision by c.revision.collectAsState()
    LaunchedEffect(revision) { vm.load() }
    ClaimsScreen(
        state,
        ClaimsActions(back = onBack, retry = vm::load, open = { onOpen(ClaimsText.route(it.id)) }, records = { onOpen(RecordsLogic.ROUTE) }),
        today = LocalDate.now(c.zone()),
    )
}

@Composable
fun ClaimsScreen(state: ClaimsState, actions: ClaimsActions, today: LocalDate = LocalDate.now(), initialFilter: ClaimsText.Filter = ClaimsText.Filter.ALL) {
    val readOnly = LocalReadOnly.current
    val summary = state.summary
    val sections = ClaimsText.sections(summary?.coverage?.isNotEmpty() == true)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(actions.back, ClaimsText.TITLE, summary?.coverage?.firstOrNull()?.insurer) {
            if (!readOnly && state.claims != null) ArrangeAction(FeatureScreens.CLAIMS, ClaimsText.TITLE, sections)
        }
        if (readOnly) {
            EmptyState(Icons.Rounded.Lock, "Only for your own claims", "Go back to your own data to see your claims.")
            return@Column
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            val claims = state.claims
            when {
                state.loading && claims == null -> Loading()
                claims == null -> ErrorCard(state.error ?: "Couldn't reach your server", actionLabel = "Try again", onAction = actions.retry)
                claims.isEmpty() && summary?.connected != true -> InfoCard(null) {
                    EmptyState(
                        Icons.AutoMirrored.Rounded.ReceiptLong, "No insurer connected",
                        "Connect Anthem in ${RecordsLogic.TITLE} to see what your plan paid and what you owe.",
                        action = { TextButton(onClick = actions.records) { Text("Open ${RecordsLogic.TITLE}") } },
                    )
                }
                else -> Sections(arrangedIn(FeatureScreens.CLAIMS, sections)) { id ->
                    when (id) {
                        ClaimsText.SECTION_YEAR -> summary?.let { YearCard(it, today, actions) }
                        ClaimsText.SECTION_COVERAGE -> summary?.coverage?.takeIf { it.isNotEmpty() }?.let { CoverageCard(it, today) }
                        ClaimsText.SECTION_CLAIMS -> ListCard(claims, today, actions, initialFilter)
                    }
                }
            }
        }
    }
}

@Composable
private fun YearCard(s: ClaimsSummary, today: LocalDate, actions: ClaimsActions) {
    InfoCard("This year", icon = Icons.Rounded.Payments, status = s.year.toString()) {
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            BigFigure(ClaimsText.money(s.planPaidCents), caption = "Your plan paid")
            BigFigure(ClaimsText.money(s.youOwedCents), caption = "You owed")
        }
        Spacer(Modifier.height(8.dp))
        Text(listOfNotNull(ClaimsText.yearLine(s).substringBefore(" · "), ClaimsText.deniedLine(s)).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
        if (s.newDenials.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            Text(if (s.newDenials.size == 1) "A new denial" else "${s.newDenials.size} new denials", style = MaterialTheme.typography.titleSmall)
            s.newDenials.forEach { c -> ClaimRow(c, today) { actions.open(c) } }
        }
    }
}

@Composable
private fun CoverageCard(coverage: List<CoverageSummary>, today: LocalDate) {
    InfoCard("Your plan", icon = Icons.Rounded.Badge) {
        coverage.forEachIndexed { i, p ->
            if (i > 0) HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            Column(Modifier.semantics(mergeDescendants = true) {}) {
                Text(p.plan ?: p.insurer, style = MaterialTheme.typography.titleSmall)
                Text(
                    listOfNotNull(
                        p.kind,
                        p.memberSince?.let { ClaimsText.day(it, today) }?.let { "since $it" },
                        if (p.active) null else p.until?.let { ClaimsText.day(it, today) }?.let { "ended $it" } ?: "ended",
                    ).joinToString(" · ").replaceFirstChar(Char::uppercase),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ListCard(claims: List<Claim>, today: LocalDate, actions: ClaimsActions, initialFilter: ClaimsText.Filter) {
    var filter by rememberSaveable { mutableStateOf(initialFilter) }
    val shown = ClaimsText.filter(claims, filter)
    InfoCard(ClaimsText.TITLE, icon = Icons.AutoMirrored.Rounded.ReceiptLong, status = claims.size.toString()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ClaimsText.Filter.entries.forEach { f ->
                val n = ClaimsText.filter(claims, f).size
                FilterChip(selected = filter == f, onClick = { filter = f }, label = { Text(if (f == ClaimsText.Filter.ALL) f.label else "${f.label} · $n") })
            }
        }
        if (shown.isEmpty()) {
            Spacer(Modifier.height(8.dp))
            Hint(
                when (filter) {
                    ClaimsText.Filter.ALL -> "No claims in the last two years."
                    ClaimsText.Filter.DENIED -> "Nothing denied in the last two years."
                    ClaimsText.Filter.PENDING -> "Nothing waiting on your insurer."
                },
            )
        }
        shown.forEachIndexed { i, c ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
            ClaimRow(c, today) { actions.open(c) }
        }
    }
}

/** A claim in a list: who, when and what; its status in words; what the person owes. */
@Composable
private fun ClaimRow(c: Claim, today: LocalDate, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Button, onClickLabel = "Open", onClick = onClick).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(ClaimsText.rowTitle(c), style = MaterialTheme.typography.titleSmall)
            Text(ClaimsText.rowLine(c, today), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ClaimsText.owe(c)?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        Spacer(Modifier.width(8.dp))
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            StatusPill(c)
            if (ClaimsText.isNew(c)) Pill("New", MaterialTheme.colorScheme.primary)
        }
    }
}

@Composable
private fun toneColor(status: ClaimStatus): Color = when (ClaimsText.tone(status)) {
    ClaimsText.Tone.GOOD -> AppTheme.status.good
    ClaimsText.Tone.PARTLY -> AppTheme.status.warn
    ClaimsText.Tone.BAD -> MaterialTheme.colorScheme.error
    ClaimsText.Tone.WAITING -> MaterialTheme.colorScheme.onSurfaceVariant
}

@Composable
private fun StatusPill(c: Claim) {
    Pill(c.statusText, toneColor(c.status), icon = if (c.status == ClaimStatus.DENIED) Icons.Rounded.WarningAmber else null)
}

// ---- One claim

data class ClaimState(val claim: Claim? = null, val loading: Boolean = true, val error: String? = null, val busy: Boolean = false)

class ClaimActions(
    val back: () -> Unit = {},
    val retry: () -> Unit = {},
    val putAway: () -> Unit = {},
)

class ClaimViewModel(private val c: Container, private val id: String) : ViewModel() {
    private val _state = MutableStateFlow(ClaimState())
    val state: StateFlow<ClaimState> = _state.asStateFlow()

    fun load() {
        if (c.viewing.value != null) return _state.update { it.copy(loading = false) }
        _state.update { it.copy(loading = it.claim == null, error = null) }
        viewModelScope.launch {
            // Opening it marks it seen: its Right now item and notification go.
            attempt { c.api.claim(id) }
                .onSuccess { claim -> _state.update { it.copy(claim = claim, loading = false) }; c.claimOpened(id) }
                .onFailure { e -> _state.update { it.copy(loading = false, error = e.message ?: "Couldn't load this claim") } }
        }
    }

    fun putAway(onDone: () -> Unit) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true) }
        viewModelScope.launch {
            attempt { c.api.dismissClaim(id) }
                .onSuccess { claim ->
                    _state.update { it.copy(claim = claim, busy = false) }
                    c.claimOpened(id)
                    c.tell("Put away. It stays in your claims.")
                    onDone()
                }
                .onFailure { e -> _state.update { it.copy(busy = false) }; c.tell(e.message ?: "Couldn't put it away just now") }
        }
    }
}

@Composable
fun ClaimRoute(id: String, onBack: () -> Unit) {
    val c = appContainer()
    val vm = viewModel(key = "claim:$id") { ClaimViewModel(c, id) }
    val state by vm.state.collectAsState()
    LaunchedEffect(id) { vm.load() }
    ClaimScreen(state, ClaimActions(back = onBack, retry = vm::load, putAway = { vm.putAway(onBack) }), today = LocalDate.now(c.zone()))
}

@Composable
fun ClaimScreen(state: ClaimState, actions: ClaimActions, today: LocalDate = LocalDate.now()) {
    val readOnly = LocalReadOnly.current
    val c = state.claim
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(actions.back, c?.let(ClaimsText::rowTitle) ?: "Claim", c?.let { ClaimsText.days(it, today) }) {
            if (!readOnly && c != null) ArrangeAction(FeatureScreens.CLAIM, "Claim", ClaimsText.claimSections(c))
        }
        if (readOnly) {
            EmptyState(Icons.Rounded.Lock, "Only for your own claims", "Go back to your own data to see your claims.")
            return@Column
        }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                state.loading && c == null -> Loading()
                c == null -> ErrorCard(state.error ?: "Couldn't load this claim", actionLabel = "Try again", onAction = actions.retry)
                else -> {
                    Summary(c)
                    Sections(arrangedIn(FeatureScreens.CLAIM, ClaimsText.claimSections(c))) { id -> ClaimSection(id, c, today) }
                    if (c.dismissedAt == null) {
                        OutlinedButton(onClick = actions.putAway, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text("Put away") }
                        Hint("It stays in your claims; it just stops asking for your attention.")
                    }
                }
            }
        }
    }
}

/** The top: its status in words, what it was for, and what the person owes. */
@Composable
private fun Summary(c: Claim) {
    InfoCard(null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(c.what ?: c.drug ?: c.type.label, style = MaterialTheme.typography.titleMedium)
                Text(c.type.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            StatusPill(c)
        }
        c.youOweCents?.let {
            Spacer(Modifier.height(12.dp))
            BigFigure(ClaimsText.money(it), caption = "What you owe")
        }
    }
}

@Composable
private fun ClaimSection(id: String, c: Claim, today: LocalDate) {
    when (id) {
        ClaimsText.SECTION_AMOUNTS -> ClaimsText.amounts(c).takeIf { it.isNotEmpty() }?.let { rows ->
            InfoCard("What it cost", icon = Icons.Rounded.RequestQuote) { Rows(rows) }
        } ?: InfoCard("What it cost", icon = Icons.Rounded.RequestQuote) { Hint("Your insurer didn't give the amounts.") }
        ClaimsText.SECTION_WHY -> {
            val bad = MaterialTheme.colorScheme.error
            InfoCard("Why it wasn't paid", icon = Icons.Rounded.WarningAmber, iconTint = bad) {
                ClaimsText.reasons(c).forEach { reason ->
                    Surface(color = bad.copy(alpha = 0.08f), shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                        Text(reason, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(12.dp))
                    }
                }
            }
        }
        ClaimsText.SECTION_TODO -> InfoCard(ClaimsText.WHAT_YOU_CAN_DO, icon = Icons.Rounded.Checklist) {
            ClaimsText.whatYouCanDo(c).forEachIndexed { i, step ->
                Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                    Text("${i + 1}.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(22.dp))
                    Text(step, style = MaterialTheme.typography.bodyMedium)
                }
            }
            Spacer(Modifier.height(4.dp))
            Hint("This is general information, not legal or financial advice.")
        }
        ClaimsText.SECTION_LINES -> InfoCard("What was on it", icon = Icons.AutoMirrored.Rounded.ReceiptLong, status = c.lines.size.toString()) {
            c.lines.forEachIndexed { i, l ->
                if (i > 0) HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                Column(Modifier.padding(vertical = 4.dp).semantics(mergeDescendants = true) {}) {
                    Text(listOfNotNull(l.what ?: "A service", ClaimsText.day(l.date, today)).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
                    ClaimsText.lineAmounts(l).takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    l.denialReasons.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }
        ClaimsText.SECTION_PRESCRIPTION -> ClaimsText.prescription(c, today).takeIf { it.isNotEmpty() }?.let { rows ->
            InfoCard("The prescription", icon = Icons.Rounded.Medication) { Rows(rows) }
        }
        ClaimsText.SECTION_NOTES -> InfoCard("Your insurer's notes", icon = Icons.AutoMirrored.Rounded.Notes) {
            c.notes.forEach { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(vertical = 3.dp)) }
        }
        ClaimsText.SECTION_DETAILS -> InfoCard("Details", icon = Icons.Rounded.Info) { Rows(ClaimsText.details(c, today)) }
    }
}

@Composable
private fun Rows(rows: List<Pair<String, String>>) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        rows.forEach { (label, value) ->
            Row(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}, verticalAlignment = Alignment.Top) {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.42f))
                Text(value, style = MaterialTheme.typography.bodyMedium, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(0.58f))
            }
        }
    }
}
