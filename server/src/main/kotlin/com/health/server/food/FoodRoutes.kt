package com.health.server.food

import com.health.api.Food
import com.health.api.FoodDay
import com.health.api.FoodEntryChange
import com.health.api.FoodEntryInput
import com.health.api.FoodSearch
import com.health.api.FoodsCleared
import com.health.api.Meal
import com.health.api.MealieConnect
import com.health.api.NutrientTargetsChange
import com.health.api.Nutrients
import com.health.api.ProcessedDay
import com.health.api.ProcessedRange
import com.health.api.ProcessedShare
import com.health.api.WaterEntry
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.auth.requireUser
import com.health.server.care.viewScope
import com.health.server.util.parseDate
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable
data class CopyRequest(val from: String, val to: String, val meal: Meal? = null)

@Serializable
data class Copied(val copied: Int)

/** The food diary, the person's foods, the food database, and water. */
fun Route.foodRoutes(services: Services) {
    route("/api/food") {
        // Ideas from what the person has eaten before, for a meal (the one it is now, without one).
        get("/suggestions") {
            val user = call.requireUser(services)
            val date = services.profiles.days(user.id).parse(call.request.queryParameters["date"]?.ifBlank { null } ?: "today", services.clock())
            val meal = call.request.queryParameters["meal"]?.ifBlank { null }?.let { text ->
                Meal.entries.firstOrNull { it.name.equals(text, ignoreCase = true) } ?: throw ApiError.badRequest("A meal is breakfast, lunch, dinner or snack")
            }
            call.respond(services.suggestions.suggestions(user.id, date, meal))
        }
        // Each nutrient's target: the reference intake for the person, its upper limit, and their own.
        get("/targets") {
            val user = call.requireUser(services)
            val date = services.profiles.days(user.id).today(services.clock())
            val (target, _) = services.days.nutritionFor(user.id, date, pregnancy = call.pregnancyShown())
            call.respond(services.nutrientTargets.settings(user.id, date, target.calories, pregnancy = call.pregnancyShown()))
        }
        put("/targets") {
            val user = call.requireUser(services)
            services.nutrientTargets.save(user.id, call.receive<NutrientTargetsChange>())
            val date = services.profiles.days(user.id).today(services.clock())
            val (target, _) = services.days.nutritionFor(user.id, date)
            call.respond(services.nutrientTargets.settings(user.id, date, target.calories))
        }
        // The share of calories from ultra-processed foods, each day and in all, for a range (up to a year).
        get("/processed") {
            val user = call.requireUser(services)
            val days = services.profiles.days(user.id)
            val today = days.today(services.clock())
            val to = call.request.queryParameters["to"]?.ifBlank { null }?.let { days.parse(it, services.clock()) } ?: today
            val from = call.request.queryParameters["from"]?.ifBlank { null }?.let { days.parse(it, services.clock()) } ?: to.minusDays(6)
            if (from.isAfter(to) || from.plusDays(366).isBefore(to)) throw ApiError.badRequest("A range is up to a year, oldest first")
            if (!processingShown(services, user.id)) throw ApiError.notFound("The ultra-processed share is turned off")
            call.respond(processedRange(services, user.id, from, to))
        }
        get("/{date}") {
            val user = call.requireUser(services)
            val date = services.profiles.days(user.id).parse(call.parameters["date"].orEmpty(), services.clock())
            call.respond(foodDay(services, user.id, date, pregnancy = call.pregnancyShown()))
        }
        post("/entries") {
            val user = call.requireUser(services)
            val entry = services.foods.log(user.id, call.receive<FoodEntryInput>())
            services.days.changedDate(user.id, LocalDate.parse(entry.date))
            call.respond(entry)
        }
        patch("/entries/{id}") {
            val user = call.requireUser(services)
            val (entry, before) = services.foods.change(user.id, call.parameters["id"].orEmpty(), call.receive<FoodEntryChange>())
            services.days.changedDate(user.id, LocalDate.parse(before))
            services.days.changedDate(user.id, LocalDate.parse(entry.date))
            call.respond(entry)
        }
        delete("/entries/{id}") {
            val user = call.requireUser(services)
            val date = services.foods.deleteEntry(user.id, call.parameters["id"].orEmpty())
            services.days.changedDate(user.id, LocalDate.parse(date))
            call.respond(mapOf("ok" to true))
        }
        post("/copy") {
            val user = call.requireUser(services)
            val request = call.receive<CopyRequest>()
            val days = services.profiles.days(user.id)
            val to = days.parse(request.to, services.clock())
            val copied = services.foods.copy(user.id, days.parse(request.from, services.clock()), to, request.meal)
            services.days.changedDate(user.id, to)
            call.respond(Copied(copied))
        }
    }

    route("/api/foods") {
        get("/search") {
            val user = call.requireUser(services)
            val query = call.request.queryParameters["q"].orEmpty().trim()
            val mine = services.foods.search(user.id, query)
            // Foods the person already has come first (the apps put Mealie's recipes next), then USDA's
            // everyday and packaged foods, then Open Food Facts: each food once.
            val found = services.foodFinder.search(user.id, query, mine)
            val goals = services.grader.goals(user.id)
            call.respond(FoodSearch(services.grader.graded(mine, goals), services.grader.graded(found.online, goals), found.problem))
        }
        get("/barcode/{code}") {
            val user = call.requireUser(services)
            val code = call.parameters["code"].orEmpty().filter { it.isDigit() }
            val food = services.foods.byBarcode(user.id, code)
                ?: services.foodFinder.barcode(user.id, code)
                ?: throw ApiError.notFound("That barcode isn't in the food database yet; add the food yourself")
            call.respond(services.grader.graded(user.id, food))
        }
        get("/recent") {
            val user = call.requireUser(services)
            call.respond(services.grader.graded(user.id, services.foods.recent(user.id)))
        }
        post {
            val user = call.requireUser(services)
            call.respond(services.grader.graded(user.id, services.foods.save(user.id, call.receive<Food>())))
        }
        put("/{id}") {
            val user = call.requireUser(services)
            call.respond(services.grader.graded(user.id, services.foods.save(user.id, call.receive<Food>(), call.parameters["id"].orEmpty())))
        }
        // Clears the person's foods (old ones from before search moved to USDA, say): what they've logged stays in the diary.
        delete {
            val user = call.requireUser(services)
            call.respond(FoodsCleared(services.foods.clear(user.id)))
        }
        delete("/{id}") {
            val user = call.requireUser(services)
            services.foods.delete(user.id, call.parameters["id"].orEmpty())
            call.respond(mapOf("ok" to true))
        }
    }

    // Mealie: never through a share (its path isn't among what a viewer may ask for).
    route("/api/mealie") {
        get { call.respond(services.mealie.status(call.requireUser(services).id)) }
        put { call.respond(services.mealie.connect(call.requireUser(services).id, call.receive<MealieConnect>())) }
        delete {
            services.mealie.disconnect(call.requireUser(services).id)
            call.respond(mapOf("ok" to true))
        }
        get("/recipes") {
            val user = call.requireUser(services)
            val found = services.mealie.recipes(user.id, call.request.queryParameters["q"].orEmpty())
            val goals = services.grader.goals(user.id)
            call.respond(found.copy(items = found.items.map { services.grader.graded(it, goals) }))
        }
        get("/recipes/{slug}") {
            val user = call.requireUser(services)
            call.respond(services.grader.graded(services.mealie.recipe(user.id, call.parameters["slug"].orEmpty()), services.grader.goals(user.id)))
        }
        get("/plan") {
            val user = call.requireUser(services)
            val date = services.profiles.days(user.id).parse(call.request.queryParameters["date"]?.ifBlank { null } ?: "today", services.clock())
            val plan = services.mealie.plan(user.id, date)
            val goals = services.grader.goals(user.id)
            call.respond(plan.copy(entries = plan.entries.map { e -> e.copy(recipe = e.recipe?.let { services.grader.graded(it, goals) }) }))
        }
    }

    route("/api/water") {
        post {
            val user = call.requireUser(services)
            val entry = services.foods.addWater(user.id, call.receive<WaterEntry>())
            services.days.changedDate(user.id, LocalDate.parse(entry.date))
            call.respond(entry)
        }
        delete("/{id}") {
            val user = call.requireUser(services)
            val date = services.foods.deleteWater(user.id, call.parameters["id"].orEmpty())
            services.days.changedDate(user.id, parseDate(date))
            call.respond(mapOf("ok" to true))
        }
    }
}

/** Whether pregnancy's nutrient targets may show: not to someone viewing a share that leaves out the cycle. */
private fun io.ktor.server.application.ApplicationCall.pregnancyShown(): Boolean =
    viewScope?.let { com.health.api.Module.CYCLE in it.modules } ?: true

suspend fun foodDay(services: Services, userId: String, date: LocalDate, pregnancy: Boolean = true): FoodDay {
    val (entries, water) = services.foods.day(userId, date)
    val (target, burned) = services.days.nutritionFor(userId, date, pregnancy)
    return FoodDay(
        date = date.toString(),
        entries = entries,
        water = water,
        totals = entries.fold(Nutrients()) { sum, e -> sum + e.nutrients },
        waterMl = water.sumOf { it.ml },
        target = target,
        burned = burned,
        processed = if (entries.isNotEmpty() && processingShown(services, userId)) Nova.share(entries) else null,
    )
}

/** Whether the ultra-processed share shows for [userId]: its field is on, and amounts of food show (not in eating disorder recovery). */
suspend fun processingShown(services: Services, userId: String): Boolean {
    val layout = services.conditions.layout(userId)
    return layout.foodNumbers && com.health.api.Fields.FOOD_PROCESSING in layout.effective
}

/** Each day's ultra-processed share in [from]..[to] (days with food only), and the whole range's. */
suspend fun processedRange(services: Services, userId: String, from: LocalDate, to: LocalDate): ProcessedRange {
    val days = services.foods.entries(userId, from, to).groupBy { it.date }.toSortedMap()
        .map { (date, list) -> ProcessedDay(date, Nova.share(list)) }
    return ProcessedRange(from.toString(), to.toString(), days, days.fold(ProcessedShare()) { sum, d -> sum + d.share })
}
