package com.health.server.food

import com.health.api.Food
import com.health.api.FoodEntry
import com.health.api.Meal
import com.health.api.Nutrients
import com.health.api.Processing
import com.health.api.ProcessingFrom
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull

class NovaTest {
    @Test
    fun ingredientMarkersMeanUltraProcessed() {
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromIngredients("Water, high fructose corn syrup, citric acid, natural flavors"))
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromIngredients("Wheat flour, sugar, palm oil, emulsifier (soy lecithin), salt"))
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromIngredients("Milk, sugar, E471, E407"))
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromIngredients("Chicken, water, modified food starch, salt"))
    }

    @Test
    fun wholeFoodsCookingIngredientsAndProcessedFoods() {
        assertEquals(Processing.UNPROCESSED, Nova.fromIngredients("Rolled oats"))
        assertEquals(Processing.UNPROCESSED, Nova.fromIngredients("Almonds, cashews, raisins"))
        assertEquals(Processing.CULINARY, Nova.fromIngredients("Extra virgin olive oil"))
        assertEquals(Processing.PROCESSED, Nova.fromIngredients("Chickpeas, water, salt"))
        assertEquals(Processing.PROCESSED, Nova.fromIngredients("Wheat flour, water, yeast, salt"))
        assertNull(Nova.fromIngredients(""))
        assertNull(Nova.fromIngredients(null))
    }

    @Test
    fun wordsAreMatchedWhole() {
        // "flavor" inside another word, and "oil" inside "boiled", don't count.
        assertEquals(Processing.UNPROCESSED, Nova.fromIngredients("Boiled potatoes"))
        assertEquals(Processing.UNPROCESSED, Nova.fromIngredients("Dextrosely, flavorsome beans"))
    }

    @Test
    fun namesOnlyWhenClear() {
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromName("Cola"))
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromName("Snacks, potato chips, plain, salted"))
        assertEquals(Processing.ULTRA_PROCESSED, Nova.fromName("Chicken nuggets"))
        assertEquals(Processing.UNPROCESSED, Nova.fromName("Bananas, raw"))
        assertEquals(Processing.UNPROCESSED, Nova.fromName("Banana"))
        assertEquals(Processing.UNPROCESSED, Nova.fromName("Eggs"))
        assertNull(Nova.fromName("Banana bread"))
        assertNull(Nova.fromName("Apple pie"))
        assertNull(Nova.fromName("Lasagna"))
        assertNull(Nova.fromName("Quick add"))
    }

    @Test
    fun aFoodKeepsWhatItAlreadyCarries() {
        val mine = Food("Granola", Nutrients(200.0), processing = Processing.PROCESSED, processingFrom = ProcessingFrom.YOU)
        assertEquals(mine, Nova.classified(mine, "Oats, sugar, maltodextrin"))
        val label = Nova.classified(Food("Granola", Nutrients(200.0)), "Oats, sugar, maltodextrin")
        assertEquals(Processing.ULTRA_PROCESSED to ProcessingFrom.INGREDIENTS, label.processing to label.processingFrom)
        val guess = Nova.classified(Food("Apples, raw", Nutrients(52.0)))
        assertEquals(Processing.UNPROCESSED to ProcessingFrom.NAME, guess.processing to guess.processingFrom)
    }

    @Test
    fun theShareNeverCountsUnknownAsNot() {
        fun entry(name: String, kcal: Double, p: Processing? = null, from: ProcessingFrom? = null) =
            FoodEntry("2026-12-01", Meal.LUNCH, name, Nutrients(kcal), processing = p, processingFrom = from)
        val share = Nova.share(
            listOf(
                entry("Soda thing", 200.0, Processing.ULTRA_PROCESSED, ProcessingFrom.OPEN_FOOD_FACTS),
                entry("Apples, raw", 100.0),
                entry("Lasagna", 700.0),
            ),
        )
        assertEquals(1000.0, share.calories, 1e-9)
        assertEquals(300.0, share.knownCalories, 1e-9)
        assertEquals(200.0, share.ultraCalories, 1e-9)
        assertEquals(100.0, share.guessedCalories, 1e-9)
        assertEquals(2.0 / 3, share.ultraShare!!, 1e-9)
        assertEquals("67% of the 30% of calories that could be told came from ultra-processed foods", Nova.say(share))
        assertNull(Nova.say(Nova.share(listOf(entry("Lasagna", 500.0)))))
    }
}
