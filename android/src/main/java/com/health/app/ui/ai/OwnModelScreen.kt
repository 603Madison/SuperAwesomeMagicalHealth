package com.health.app.ui.ai

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cancel
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.AiModelGuide
import com.health.api.AiModelTestResult
import com.health.api.AiModelTier
import com.health.api.AiOwnModel
import com.health.api.AiOwnModelInput
import com.health.app.Container
import com.health.app.attempt
import com.health.app.net.aiModels
import com.health.app.net.aiOwnModel
import com.health.app.net.deleteAiOwnModel
import com.health.app.net.saveAiOwnModel
import com.health.app.net.testAiOwnModel
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.Hint
import com.health.app.ui.components.InfoCard
import com.health.app.ui.components.LabeledSwitch
import com.health.app.ui.components.Loading
import com.health.app.ui.components.appContainer
import com.health.app.ui.theme.AppTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/*
 * You › Assistant › Your own model, where the server's admin allows it: a self-hosted model the
 * person runs (Ollama, Open WebUI, LM Studio…) used for everything the assistant does for them, so
 * nothing goes to a company's cloud. Its key is sealed on the server (under their own key where
 * they have one) and never comes back. A test on a made-up month, never their data, and the
 * suggested open models by memory. The web's is OwnModelSetup in pages/Assistant.tsx.
 */

data class OwnModelState(
    val loading: Boolean = true,
    val saved: AiOwnModel? = null,
    val guide: AiModelGuide? = null,
    val busy: Boolean = false,
    val testing: Boolean = false,
    val test: AiModelTestResult? = null,
)

class OwnModelViewModel(private val c: Container) : ViewModel() {
    private val _state = MutableStateFlow(OwnModelState())
    val state: StateFlow<OwnModelState> = _state.asStateFlow()

    fun load() = viewModelScope.launch {
        attempt { c.api.aiOwnModel() }
            .onSuccess { own -> _state.update { it.copy(saved = own, loading = false) } }
            .onFailure { e -> _state.update { it.copy(loading = false) }; c.tell(AiText.error(e)) }
        attempt { c.api.aiModels() }.onSuccess { g -> _state.update { it.copy(guide = g) } }
    }

    fun save(input: AiOwnModelInput) = viewModelScope.launch {
        _state.update { it.copy(busy = true) }
        attempt { c.api.saveAiOwnModel(input) }
            .onSuccess { own -> _state.update { it.copy(saved = own, test = null) }; c.tell("Saved") }
            .onFailure { c.tell(AiText.error(it)) }
        _state.update { it.copy(busy = false) }
    }

    fun remove() = viewModelScope.launch {
        attempt { c.api.deleteAiOwnModel() }
            .onSuccess { _state.update { it.copy(saved = null, test = null) }; c.tell("Removed") }
            .onFailure { c.tell(AiText.error(it)) }
    }

    fun test() = viewModelScope.launch {
        _state.update { it.copy(testing = true, test = null) }
        attempt { c.api.testAiOwnModel() }
            .onSuccess { r -> _state.update { it.copy(test = r) } }
            .onFailure { c.tell(AiText.error(it)) }
        _state.update { it.copy(testing = false) }
    }
}

class OwnModelActions(
    val back: () -> Unit = {},
    val save: (AiOwnModelInput) -> Unit = {},
    val remove: () -> Unit = {},
    val test: () -> Unit = {},
)

@Composable
fun OwnModelRoute(onBack: () -> Unit) {
    val c = appContainer()
    val vm = viewModel { OwnModelViewModel(c) }
    val state by vm.state.collectAsState()
    LaunchedEffect(Unit) { vm.load() }
    if (LocalReadOnly.current) {
        Column(Modifier.fillMaxSize()) {
            BackBar(onBack, OWN_TITLE)
            EmptyState(Icons.Rounded.Dns, "Only for your own data", "Go back to your own data to set this up.")
        }
        return
    }
    OwnModelScreen(state, OwnModelActions(back = onBack, save = { vm.save(it) }, remove = { vm.remove() }, test = { vm.test() }))
}

const val OWN_TITLE = "Your own model"

@Composable
fun OwnModelScreen(state: OwnModelState, actions: OwnModelActions) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
        BackBar(actions.back, OWN_TITLE)
        if (state.loading) {
            Loading()
            return@Column
        }
        val saved = state.saved
        // Keyed on what's saved, so the form starts from it once it's loaded.
        var address by remember(saved) { mutableStateOf(saved?.baseUrl ?: "") }
        var model by remember(saved) { mutableStateOf(saved?.model ?: "") }
        var key by remember(saved) { mutableStateOf("") }
        var vision by remember(saved) { mutableStateOf(saved?.vision ?: false) }
        var use by remember(saved) { mutableStateOf(saved?.use ?: true) }
        Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Use a model you run yourself, like Ollama on your own computer. Your questions and the notes on your data then go from your server to that address, and to no company's cloud.",
                style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(horizontal = 4.dp),
            )
            InfoCard("Where it is", icon = Icons.Rounded.Dns) {
                OutlinedTextField(
                    address, { address = it.take(300) }, label = { Text("Address") },
                    placeholder = { Text("http://192.168.1.20:11434/v1") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth(),
                )
                Hint("Ollama: http://its-address:11434/v1 · Open WebUI: http://its-address:3000/api · LM Studio: http://its-address:1234/v1")
                OutlinedTextField(
                    model, { model = it.take(200) }, label = { Text("Model") }, placeholder = { Text("qwen3.5:9b") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                OutlinedTextField(
                    key, { key = it.take(500) }, label = { Text(if (saved?.hasKey == true) "Key (saved: leave empty to keep it)" else "Key, if it needs one") },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                )
                LabeledSwitch("It can look at photos", vision, { vision = it }, subtitle = "For food photo estimates: only for a model with vision")
                LabeledSwitch("Use it for my assistant", use, { use = it }, subtitle = "Questions and notes on your data go to this model instead of the server's")
                Hint("It needs to be reachable from your server. A home address only works where your server's admin allows it.", Modifier.padding(top = 8.dp))
            }
            Button(
                enabled = !state.busy && address.isNotBlank() && model.isNotBlank(),
                onClick = { actions.save(AiOwnModelInput(address.trim(), model.trim(), key.takeIf { it.isNotEmpty() }, vision, use)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Save") }
            if (saved != null) {
                OutlinedButton(enabled = !state.testing, onClick = actions.test, modifier = Modifier.fillMaxWidth()) {
                    if (state.testing) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.size(8.dp))
                    }
                    Text(if (state.testing) "Testing… this can take a minute" else "Test it")
                }
                state.test?.let { TestResult(it) }
                TextButton(onClick = actions.remove, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Remove my model") }
            }
            state.guide?.let { Guide(it) }
        }
    }
}

/** A model test's result: each check, and what to make of it. */
@Composable
fun TestResult(result: AiModelTestResult) {
    InfoCard("${result.model} · ${"%.1f".format(result.millis / 1000.0)} s", icon = Icons.Rounded.Memory) {
        result.checks.forEach { check ->
            Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.Top) {
                Icon(
                    if (check.passed) Icons.Rounded.CheckCircle else Icons.Rounded.Cancel,
                    if (check.passed) "Passed" else "Didn't pass",
                    Modifier.padding(top = 2.dp).size(16.dp),
                    tint = if (check.passed) AppTheme.status.good else MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.size(8.dp))
                Text("${check.name}: ${check.detail}", style = MaterialTheme.typography.bodyMedium)
            }
        }
        Text(result.summary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
        Hint("The test uses a made-up month, never anyone's real data.")
    }
}

/** Suggested open models, by how much memory the machine running them has. */
@Composable
fun Guide(guide: AiModelGuide) {
    InfoCard("Models that work well here", icon = Icons.Rounded.Memory) {
        Hint("Open models that work well with this app, by how much memory the machine running them has (a graphics card's, or a Mac's). Checked ${guide.checked}.")
        guide.tiers.forEachIndexed { i, tier ->
            if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Tier(tier)
        }
        guide.notes.forEach { Hint(it, Modifier.padding(top = 4.dp)) }
    }
}

@Composable
private fun Tier(tier: AiModelTier) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClickLabel = if (open) "Hide" else "Show") { open = !open },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(tier.memory, style = MaterialTheme.typography.titleSmall)
            Text(tier.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
    }
    if (open) {
        tier.models.forEach { m ->
            Column(Modifier.padding(start = 8.dp, bottom = 8.dp)) {
                Text(m.name, style = MaterialTheme.typography.bodyLarge)
                Text(Noticed.pull(m), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace), color = MaterialTheme.colorScheme.primary)
                Text(Noticed.facts(m), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(m.why, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
