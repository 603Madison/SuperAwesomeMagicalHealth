package com.health.app.ui.food

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Restaurant
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.health.api.Food
import com.health.api.Meal
import com.health.api.Nutrients
import com.health.app.attempt
import com.health.app.net.portion
import com.health.app.ui.Format
import com.health.app.ui.care.LocalReadOnly
import com.health.app.ui.components.BackBar
import com.health.app.ui.components.CardItem
import com.health.app.ui.components.EmptyState
import com.health.app.ui.components.ErrorCard
import com.health.app.ui.components.Hint
import com.health.app.ui.components.Pill
import com.health.app.ui.components.SearchField
import com.health.app.ui.components.SectionTitle
import com.health.app.ui.settings.PausedNote
import com.health.app.ui.settings.WhereDataGoes
import com.health.app.ui.components.appContainer
import com.health.app.ui.log.NumberField
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.time.LocalDate

class AddFoodActions(
    val back: () -> Unit = {},
    val query: (String) -> Unit = {},
    val pick: (Food?) -> Unit = {},
    val scan: () -> Unit = {},
    val add: (Food, Double) -> Unit = { _, _ -> },
    val quickAdd: (String, Nutrients) -> Unit = { _, _ -> },
    val create: (Food, Double) -> Unit = { _, _ -> },
    val dismissUnknown: () -> Unit = {},
    val snap: () -> Unit = {},
    /** Opens a page (a Mealie recipe's) in the browser. */
    val openLink: (String) -> Unit = {},
    /** Opens Settings › Where your data goes (where Mealie or the assistant is paused). */
    val privacy: () -> Unit = {},
    /** "How much did I have?" from a photo, in the servings dialog (PortionPhoto); none: not offered. */
    val portion: PortionAsk? = null,
    /** Removes one of the person's foods, or all of them (GradeUi.kt); the diary stays as it is. */
    val removeFood: (Food) -> Unit = {},
    val clearFoods: () -> Unit = {},
    /** Low-data mode's "Do it anyway": food databases are searched now. */
    val searchAnyway: () -> Unit = {},
)

@Composable
fun AddFoodRoute(date: LocalDate, meal: Meal, onDone: () -> Unit, onPrivacy: () -> Unit = {}) {
    val c = appContainer()
    val vm = viewModel(key = "add-$date-$meal") { AddFoodViewModel(c, date, meal) }
    val state by vm.state.collectAsState()
    LaunchedEffect(state.done) { if (state.done) onDone() }
    val scanner = rememberLauncherForActivityResult(ScanContract()) { result -> result.contents?.let(vm::barcode) }
    val uri = LocalUriHandler.current
    var snapping by rememberSaveable { mutableStateOf(false) }
    if (snapping && !LocalReadOnly.current) {
        FoodPhotoRoute(date, meal, onBack = { snapping = false }, onDone = onDone)
        return
    }
    AddFoodScreen(
        meal, if (LocalReadOnly.current) state.copy(photoOffer = null, mealieOn = false, mealiePaused = false) else state,
        AddFoodActions(
            back = onDone,
            query = vm::query,
            pick = vm::pick,
            scan = {
                scanner.launch(
                    ScanOptions()
                        .setDesiredBarcodeFormats(ScanOptions.EAN_13, ScanOptions.EAN_8, ScanOptions.UPC_A, ScanOptions.UPC_E)
                        .setPrompt("Point at the barcode on the packet")
                        .setBeepEnabled(false)
                        .setOrientationLocked(false),
                )
            },
            add = vm::add,
            quickAdd = vm::quickAdd,
            create = vm::create,
            dismissUnknown = vm::dismissUnknown,
            snap = { snapping = true },
            openLink = { link -> attempt { uri.openUri(link) } },
            privacy = onPrivacy,
            portion = { photo, pack, food, note -> c.api.portion(photo, pack, food, note) },
            removeFood = vm::removeFood,
            clearFoods = vm::clearFoods,
            searchAnyway = vm::searchAnyway,
        ),
        net = c.net.collectAsState().value,
        numbers = com.health.app.ui.components.foodNumbers(),
        micros = showsMicros(),
    )
}

/**
 * Finding a food to add. Without [numbers] (eating disorder recovery), no calories or macros on the
 * foods; with [micros], the vitamins and minerals they carry, and "More nutrients" for new ones.
 * With Mealie connected, its recipes are a group of their own ("Your Mealie"): those with
 * nutrition add like any food, the rest show quietly.
 */
@Composable
fun AddFoodScreen(meal: Meal, state: AddFoodState, actions: AddFoodActions, numbers: Boolean = true, micros: Boolean = false, net: com.health.app.net.NetState = com.health.app.net.NetState.NORMAL) {
    var quick by remember { mutableStateOf(false) }
    var creating by remember { mutableStateOf<String?>(null) }
    val readOnly = LocalReadOnly.current

    Column(Modifier.fillMaxSize()) {
        BackBar(actions.back, "Add to ${meal.label.lowercase()}")
        SearchField(state.query, actions.query, "Search foods", busy = state.searching, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.photoOffer == PhotoOffer.READY) {
                FilledTonalButton(onClick = actions.snap, contentPadding = PaddingValues(horizontal = 14.dp)) {
                    Icon(Icons.Rounded.PhotoCamera, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Snap a photo")
                }
            }
            FilledTonalButton(onClick = actions.scan, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Rounded.QrCodeScanner, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Scan barcode")
            }
            // Quick add is calories by hand: not when amounts of food don't show.
            if (numbers) {
                FilledTonalButton(onClick = { quick = true }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                    Icon(Icons.Rounded.Bolt, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("Quick add")
                }
            }
            FilledTonalButton(onClick = { creating = "" }, contentPadding = PaddingValues(horizontal = 14.dp)) {
                Icon(Icons.Rounded.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text("New food")
            }
        }
        if (state.photoOffer == PhotoOffer.SETTINGS) Hint(FoodPhotoText.SETTINGS_LINE, Modifier.padding(horizontal = 20.dp))
        if (state.photoOffer == PhotoOffer.PAUSED) {
            PausedNote(WhereDataGoes.paused(FoodPhotoText.PAUSED_WHAT), Modifier.padding(start = 20.dp, end = 16.dp, top = 2.dp, bottom = 4.dp), onOpen = actions.privacy)
        }
        state.error?.let { ErrorCard(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
        if (state.searchedMine) {
            com.health.app.ui.components.LowDataNote(
                com.health.app.net.Traffic.FOOD_SEARCH, net, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), onAnyway = actions.searchAnyway,
            )
        }

        val results = state.results
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (results == null) {
                if (state.recent.isEmpty()) {
                    item {
                        EmptyState(
                            Icons.Rounded.Restaurant, "Find a food",
                            if (numbers) "Search by name, scan a packet's barcode, or quick-add calories. Foods you log show up here next time."
                            else "Search by name or scan a packet's barcode. Foods you log show up here next time.",
                        )
                    }
                } else {
                    val own = !readOnly
                    item { MyFoodsTitle(if (own) actions.clearFoods else null) }
                    items(state.recent.size) { i ->
                        val food = state.recent[i]
                        CardItem(i, state.recent.size) { FoodRow(food, numbers, micros, onRemove = if (own) ({ actions.removeFood(food) }) else null) { actions.pick(food) } }
                    }
                }
            } else {
                val mealie = MealieText.group(state.mealieOn, state.query, state.mealie, state.mealieSearching)
                val mine = MealieText.mine(results.mine, mealie)
                if (mine.isNotEmpty()) {
                    item { SectionTitle("Your foods") }
                    items(mine.size) { i -> CardItem(i, mine.size) { FoodRow(mine[i], numbers, micros) { actions.pick(mine[i]) } } }
                }
                if (mealie != null) {
                    item { SectionTitle(MealieText.GROUP) }
                    val recipes = mealie.recipes
                    items(recipes.size) { i ->
                        CardItem(i, recipes.size) {
                            val food = recipes[i].food
                            if (food != null) FoodRow(food, numbers, micros) { actions.pick(food) } else NoNutritionRow(recipes[i], actions.openLink)
                        }
                    }
                    mealie.line?.let { line -> item { Hint(line, Modifier.padding(horizontal = 20.dp, vertical = if (recipes.isEmpty()) 0.dp else 8.dp)) } }
                } else if (state.mealiePaused && state.query.trim().length >= MealieText.MIN_QUERY) {
                    item { SectionTitle(MealieText.GROUP) }
                    item { PausedNote(WhereDataGoes.paused("Mealie"), Modifier.padding(start = 20.dp, end = 16.dp), onOpen = actions.privacy) }
                }
                // USDA's foods, then Open Food Facts' where it filled in, each under its name.
                FoodSources.groups(results.online).forEach { (title, foods) ->
                    item { SectionTitle(title) }
                    items(foods.size) { i -> CardItem(i, foods.size) { FoodRow(foods[i], numbers, micros) { actions.pick(foods[i]) } } }
                }
                if (state.searchedMine) {
                    // Low-data mode: food databases weren't asked (the note above says so), so nothing is said of them here.
                    if (results.mine.isEmpty()) item { Hint("None of your own foods match. Try fewer words, or make it a new food.", Modifier.padding(horizontal = 20.dp)) }
                } else if (results.online.isEmpty()) {
                    item { SectionTitle(FoodSources.NONE_TITLE) }
                    item { Hint(results.onlineError ?: "Nothing found. Try fewer words, or make it a new food.", Modifier.padding(horizontal = 20.dp)) }
                } else {
                    // A note beside what was found (USDA's list on its way to the server).
                    results.onlineError?.let { note -> item { Hint(note, Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) } }
                }
            }
        }
    }

    state.picked?.let { food ->
        ServingsDialog(food, numbers, micros, makes = MealieText.makes(food, state.mealie?.items.orEmpty()), onDismiss = { actions.pick(null) },
            portion = actions.portion.takeIf { state.photoOffer == PhotoOffer.READY }) { actions.add(food, it) }
    }
    state.unknownBarcode?.let { code ->
        AlertDialog(
            onDismissRequest = actions.dismissUnknown,
            title = { Text("Not known yet") },
            text = { Text(FoodSources.unknownBarcode(code)) },
            confirmButton = { TextButton(onClick = { creating = code; actions.dismissUnknown() }) { Text("Add it") } },
            dismissButton = { TextButton(onClick = actions.dismissUnknown) { Text("Not now") } },
        )
    }
    if (quick) QuickAddDialog(micros, onDismiss = { quick = false }) { name, n -> actions.quickAdd(name, n); quick = false }
    creating?.let { barcode -> NewFoodDialog(barcode.ifBlank { null }, micros, onDismiss = { creating = null }) { food, servings -> actions.create(food, servings); creating = null } }
}

@Composable
fun FoodRow(food: Food, numbers: Boolean = true, micros: Boolean = false, onRemove: (() -> Unit)? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(food.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                listOfNotNull(food.brand, food.serving).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (micros) CarriedLine(food.nutrients)
            // Said only where it's ultra-processed: the rest would be noise in a list.
            if (food.processing == com.health.api.Processing.ULTRA_PROCESSED && showsProcessing()) {
                ProcessingText.note(food.processing, food.processingFrom)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (numbers) {
            Spacer(Modifier.width(12.dp))
            Column(horizontalAlignment = Alignment.End) {
                Text(Format.number(food.nutrients.calories), style = MaterialTheme.typography.titleSmall)
                Text("kcal", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        food.grade?.let { Spacer(Modifier.width(12.dp)); GradeBadge(it) }
        onRemove?.let { RemoveFoodButton(food.name, it) }
    }
}

/**
 * How much of [food]: a stepper in quarter servings, with what that amount holds (unless amounts of
 * food don't show: [numbers]). A Mealie recipe says how many servings it [makes], when known.
 */
@Composable
fun ServingsDialog(food: Food, numbers: Boolean = true, micros: Boolean = false, makes: Double? = null, onDismiss: () -> Unit, portion: PortionAsk? = null, onAdd: (Double) -> Unit) {
    var servings by remember { mutableDoubleStateOf(1.0) }
    var text by remember { mutableStateOf("1") }
    fun set(v: Double) {
        servings = v.coerceIn(0.25, 50.0)
        text = Format.compact(servings)
    }
    val n = food.nutrients * servings
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(food.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                listOfNotNull(food.brand, FoodSources.name(food.source)).takeIf { it.isNotEmpty() }?.let {
                    Hint(it.joinToString(" · "))
                }
                GradeReasons(food.grade)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FilledTonalIconButton(onClick = { set(servings - 0.25) }) { Icon(Icons.Rounded.Remove, "Less") }
                    OutlinedTextField(
                        text, { t -> text = t; Format.parse(t)?.takeIf { it > 0 }?.let { servings = it } },
                        singleLine = true,
                        label = { Text("Servings") },
                        textStyle = MaterialTheme.typography.titleMedium.copy(textAlign = TextAlign.Center),
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    FilledTonalIconButton(onClick = { set(servings + 0.25) }) { Icon(Icons.Rounded.Add, "More") }
                }
                Hint(MealieText.servingLine(food, makes))
                portion?.let { ask -> PortionPhoto(food, makes, ask) { v -> servings = v; text = PortionText.text(v) } }
                if (numbers) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
                        Nutrient(Format.number(n.calories), "kcal")
                        Nutrient("${Format.number(n.protein)} g", "protein")
                        Nutrient("${Format.number(n.carbs)} g", "carbs")
                        Nutrient("${Format.number(n.fat)} g", "fat")
                    }
                }
                if (numbers && micros) CarriedList(n)
            }
        },
        confirmButton = { TextButton(enabled = servings > 0, onClick = { onAdd(servings) }) { Text("Add") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun Nutrient(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleSmall)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Just the numbers: calories, and macros if you know them (and, with [micros], more nutrients). */
@Composable
fun QuickAddDialog(micros: Boolean = false, onDismiss: () -> Unit, onAdd: (String, Nutrients) -> Unit) {
    var more by remember { mutableStateOf(mapOf<String, String>()) }
    var name by remember { mutableStateOf("") }
    var kcal by remember { mutableStateOf("") }
    var protein by remember { mutableStateOf("") }
    var carbs by remember { mutableStateOf("") }
    var fat by remember { mutableStateOf("") }
    val calories = Format.parse(kcal)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Quick add") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("What was it? (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                NumberField(kcal, { kcal = it }, "Calories", suffix = "kcal", decimals = false)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(protein, { protein = it }, "Protein", Modifier.weight(1f), suffix = "g")
                    NumberField(carbs, { carbs = it }, "Carbs", Modifier.weight(1f), suffix = "g")
                    NumberField(fat, { fat = it }, "Fat", Modifier.weight(1f), suffix = "g")
                }
                if (micros) MoreNutrients(more, { more = it })
            }
        },
        confirmButton = {
            val (typed, problem) = MicroText.typed(Nutrients(calories ?: 0.0, Format.parse(protein) ?: 0.0, Format.parse(carbs) ?: 0.0, Format.parse(fat) ?: 0.0), more)
            TextButton(enabled = calories != null && calories >= 0 && problem == null, onClick = { onAdd(name.trim(), typed) }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A food of the person's own, kept for next time (with its [barcode], if it came from a scan). */
@Composable
fun NewFoodDialog(barcode: String?, micros: Boolean = false, startOpen: Boolean = false, onDismiss: () -> Unit, onSave: (Food, Double) -> Unit) {
    var more by remember { mutableStateOf(mapOf<String, String>()) }
    var name by remember { mutableStateOf("") }
    var brand by remember { mutableStateOf("") }
    var serving by remember { mutableStateOf("1 serving") }
    var grams by remember { mutableStateOf("") }
    var kcal by remember { mutableStateOf("") }
    var protein by remember { mutableStateOf("") }
    var carbs by remember { mutableStateOf("") }
    var fat by remember { mutableStateOf("") }
    val calories = Format.parse(kcal)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New food") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                barcode?.let { Pill("Barcode $it", MaterialTheme.colorScheme.primary) }
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(brand, { brand = it }, label = { Text("Brand (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(serving, { serving = it }, label = { Text("A serving is") }, singleLine = true, modifier = Modifier.weight(1.4f))
                    NumberField(grams, { grams = it }, "Weighs", Modifier.weight(1f), suffix = "g")
                }
                Spacer(Modifier.height(2.dp))
                Hint("In one serving:")
                NumberField(kcal, { kcal = it }, "Calories", suffix = "kcal", decimals = false)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(protein, { protein = it }, "Protein", Modifier.weight(1f), suffix = "g")
                    NumberField(carbs, { carbs = it }, "Carbs", Modifier.weight(1f), suffix = "g")
                    NumberField(fat, { fat = it }, "Fat", Modifier.weight(1f), suffix = "g")
                }
                if (micros) MoreNutrients(more, { more = it }, startOpen)
            }
        },
        confirmButton = {
            // Fibre and the rest: only what's filled in (a blank stays unknown).
            val (typed, problem) = MicroText.typed(Nutrients(calories ?: 0.0, Format.parse(protein) ?: 0.0, Format.parse(carbs) ?: 0.0, Format.parse(fat) ?: 0.0), more)
            TextButton(enabled = name.isNotBlank() && calories != null && problem == null, onClick = {
                onSave(
                    Food(
                        name = name.trim(),
                        brand = brand.trim().ifBlank { null },
                        serving = serving.trim().ifBlank { "1 serving" },
                        servingGrams = Format.parse(grams),
                        barcode = barcode,
                        nutrients = typed,
                    ),
                    1.0,
                )
            }) { Text("Save and add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
