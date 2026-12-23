package com.health.server.food

import com.health.api.Food
import com.health.api.FoodEntry
import com.health.api.Processing
import com.health.api.ProcessedShare
import com.health.api.ProcessingFrom
import java.util.Locale

/**
 * How processed a food is, on the NOVA scale, told on this server from what it already has: a
 * short public rule list, so nothing about what someone eats leaves it. Pure.
 *
 * In order: what the person said ([ProcessingFrom.YOU]); Open Food Facts' own group; the food's
 * ingredient list (markers of ultra-processing: ingredients and additives not used in home
 * cooking, as in NOVA's definition and Open Food Facts' marker list); then a best guess from its
 * name, only where the name is clear. Anything else stays unknown, which is never the same as
 * "not ultra-processed".
 */
object Nova {
    /**
     * Ingredients and additives that mark a food as ultra-processed (NOVA group 4): sugars and
     * proteins made industrially, modified fats and starches, flavourings, colours, emulsifiers,
     * thickeners and sweeteners not used at home. Matched as whole words in a lower-case list.
     */
    val ULTRA_MARKERS: List<String> = listOf(
        // Sugars and starches made industrially.
        "high fructose corn syrup", "high-fructose corn syrup", "corn syrup", "glucose syrup", "glucose-fructose", "fructose syrup",
        "invert sugar", "dextrose", "maltodextrin", "isoglucose", "polydextrose",
        "modified starch", "modified corn starch", "modified food starch", "modified tapioca starch", "modified potato starch",
        // Proteins made industrially.
        "protein isolate", "soy protein isolate", "whey protein isolate", "milk protein concentrate", "hydrolyzed", "hydrolysed",
        "textured vegetable protein", "mechanically separated", "casein", "caseinate",
        // Fats changed industrially.
        "hydrogenated", "interesterified",
        // Flavours and flavour enhancers.
        "natural flavor", "natural flavors", "natural flavour", "natural flavours", "artificial flavor", "artificial flavors",
        "artificial flavour", "artificial flavours", "flavoring", "flavorings", "flavouring", "flavourings",
        "monosodium glutamate", "disodium inosinate", "disodium guanylate", "yeast extract",
        // Colours.
        "artificial color", "artificial colour", "color added", "colour added", "caramel color", "caramel colour",
        "red 40", "yellow 5", "yellow 6", "blue 1", "blue 2", "titanium dioxide",
        // Emulsifiers, thickeners, glazing agents.
        "emulsifier", "emulsifiers", "mono- and diglycerides", "mono and diglycerides", "monoglycerides", "diglycerides",
        "polysorbate", "lecithin", "carrageenan", "carboxymethylcellulose", "cellulose gum", "methylcellulose",
        "sodium stearoyl lactylate", "datem", "polyglycerol",
        // Sweeteners other than sugar.
        "sucralose", "aspartame", "acesulfame", "saccharin", "neotame", "advantame", "steviol glycosides", "erythritol",
        "sorbitol", "maltitol", "xylitol",
    )

    /** E numbers that mark ultra-processing: colours (E1xx), emulsifiers and thickeners, flavour enhancers (E6xx) and sweeteners (E9xx). */
    private val E_NUMBER = Regex("""\be\s?-?(1[0-9]{2}[a-z]?|4(0[7-9]|1[0-8]|3[2-6]|6[0-9]|7[0-9]|8[0-1])|62[0-9]|63[0-9]|95[0-9]|96[0-9])\b""")

    /** Culinary ingredients (NOVA group 2): on their own they're group 2, added to whole foods they make group 3. */
    private val CULINARY = listOf(
        "salt", "sea salt", "sugar", "cane sugar", "brown sugar", "honey", "maple syrup", "molasses", "vinegar",
        "oil", "olive oil", "vegetable oil", "canola oil", "sunflower oil", "coconut oil", "butter", "lard", "starch", "cornstarch",
    )

    /** Name words (USDA's own categories, and plain names) that mean ultra-processed where there's no ingredient list. */
    private val ULTRA_NAMES = listOf(
        "soda", "cola", "soft drink", "carbonated beverage", "beverages, carbonated", "energy drink", "sports drink",
        "potato chips", "tortilla chips", "corn chips", "crisps", "cheese puffs", "snacks,", "pretzels",
        "cookie", "cookies", "candy", "candies", "gummy", "gummies", "chocolate bar", "candy bar", "marshmallow",
        "doughnut", "donut", "snack cake", "toaster pastr", "granola bar", "protein bar", "cereal bar", "breakfast bar",
        "cereals ready-to-eat", "breakfast cereal", "frosted", "instant noodles", "ramen noodle", "cup noodles",
        "hot dog", "frankfurter", "bologna", "luncheon meat", "chicken nuggets", "nuggets", "fish sticks",
        "fast foods,", "fast food", "frozen dinner", "tv dinner", "microwave", "ice cream", "frozen yogurt",
        "margarine", "non-dairy creamer", "coffee creamer", "whipped topping", "processed cheese", "american cheese", "cheese spread",
        "protein shake", "meal replacement", "infant formula",
    )

    /** Plain names of whole foods (a name of a few words that starts with one, and nothing in [ULTRA_NAMES]). */
    private val WHOLE_NAMES = setOf(
        "apple", "apples", "banana", "bananas", "orange", "oranges", "pear", "grapes", "strawberries", "blueberries", "raspberries",
        "peach", "plum", "mango", "pineapple", "watermelon", "melon", "kiwi", "cherries", "avocado", "lemon", "lime",
        "carrot", "carrots", "broccoli", "spinach", "kale", "lettuce", "tomato", "tomatoes", "cucumber", "potato", "potatoes",
        "sweet potato", "onion", "garlic", "peppers", "zucchini", "cauliflower", "cabbage", "celery", "mushrooms", "peas",
        "egg", "eggs", "milk", "water", "oats", "rolled oats", "oatmeal", "rice", "brown rice", "quinoa", "lentils", "beans",
        "black beans", "chickpeas", "tofu", "almonds", "walnuts", "peanuts", "cashews", "chicken breast", "chicken thigh",
        "salmon", "tuna", "cod", "shrimp", "beef", "steak", "ground beef", "pork chop", "turkey breast", "plain yogurt",
        "greek yogurt, plain", "coffee", "black coffee", "tea", "green tea",
    )

    /** Words that make a "whole" name something else ("apple pie", "banana bread", "chicken nuggets"). */
    private val MADE_WORDS = listOf(
        "pie", "bread", "cake", "muffin", "bar", "chips", "juice drink", "flavored", "flavoured", "sweetened", "candied", "fried",
        "breaded", "battered", "sauce", "pudding", "cookie", "smoothie", "shake", "nuggets", "sausage", "jerky", "cereal", "pastry",
    )

    /** Group from an ingredient list; null when there isn't one to read. */
    fun fromIngredients(text: String?): Processing? {
        val list = text?.lowercase(Locale.ROOT)?.trim()?.removeSuffix(".")?.takeIf { it.length >= 2 } ?: return null
        if (ULTRA_MARKERS.any { has(list, it) } || E_NUMBER.containsMatchIn(list)) return Processing.ULTRA_PROCESSED
        val parts = list.split(',', ';', '(', ')', '[', ']').map { it.trim().removePrefix("and ").trim() }.filter { it.isNotEmpty() }
        val culinary = parts.count { p -> CULINARY.any { p == it || p.endsWith(" $it") } }
        return when {
            parts.size == 1 && culinary == 1 -> Processing.CULINARY
            parts.size <= 1 -> Processing.UNPROCESSED
            culinary == parts.size -> Processing.CULINARY
            culinary > 0 -> Processing.PROCESSED
            else -> Processing.UNPROCESSED
        }
    }

    /** A best guess from a food's name alone; null unless the name is clear either way. */
    fun fromName(name: String): Processing? {
        val n = name.lowercase(Locale.ROOT).trim()
        if (n.isEmpty()) return null
        if (ULTRA_NAMES.any { has(n, it.trimEnd(',')) && (!it.endsWith(",") || n.startsWith(it)) }) return Processing.ULTRA_PROCESSED
        if (MADE_WORDS.any { has(n, it) }) return null
        // USDA's everyday foods say ", raw" or ", fresh" when that's what they are.
        if (Regex(""",\s*(raw|fresh)\b""").containsMatchIn(n)) return Processing.UNPROCESSED
        val words = n.split(Regex("""[\s,]+""")).filter { it.isNotEmpty() }
        if (words.size <= 3 && WHOLE_NAMES.any { n == it || n.startsWith("$it,") || n.startsWith("$it ") && words.size <= 2 }) return Processing.UNPROCESSED
        return null
    }

    /**
     * [food] with its processing where it can be told: what it already carries (the person's own
     * say, or Open Food Facts'), else from [ingredients], else a guess from its name.
     */
    fun classified(food: Food, ingredients: String? = null): Food {
        if (food.processing != null && food.processingFrom != null) return food
        fromIngredients(ingredients)?.let { return food.copy(processing = it, processingFrom = ProcessingFrom.INGREDIENTS) }
        fromName(food.name)?.let { return food.copy(processing = it, processingFrom = ProcessingFrom.NAME) }
        return food.copy(processing = null, processingFrom = null)
    }

    /** The share of [entries]' calories from ultra-processed foods (an entry without known processing is guessed by name). */
    fun share(entries: List<FoodEntry>): ProcessedShare = entries.fold(ProcessedShare()) { sum, e ->
        val kcal = e.nutrients.calories.takeIf { it.isFinite() && it > 0 } ?: 0.0
        val (group, from) = if (e.processing != null) e.processing to e.processingFrom else fromName(e.name) to ProcessingFrom.NAME
        sum + ProcessedShare(
            calories = kcal,
            knownCalories = if (group != null) kcal else 0.0,
            ultraCalories = if (group == Processing.ULTRA_PROCESSED) kcal else 0.0,
            guessedCalories = if (group != null && from == ProcessingFrom.NAME) kcal else 0.0,
        )
    }

    /** Whether [needle] is in [text] as whole words. */
    private fun has(text: String, needle: String): Boolean {
        var from = 0
        while (true) {
            val i = text.indexOf(needle, from)
            if (i < 0) return false
            val before = i == 0 || !text[i - 1].isLetterOrDigit()
            val end = i + needle.length
            val after = end >= text.length || !text[end].isLetterOrDigit() || needle.last() == '-'
            if (before && after) return true
            from = i + 1
        }
    }

    /** What [share] says, plainly: "About 40% of the calories we could tell (82% of them) were ultra-processed." Null when nothing could be told. */
    fun say(share: ProcessedShare): String? {
        val ultra = share.ultraShare ?: return null
        val pct = Math.round(ultra * 100)
        val coverage = share.coverage ?: return null
        val of = if (coverage >= 0.995) "of calories" else "of the ${Math.round(coverage * 100)}% of calories that could be told"
        return "$pct% $of came from ultra-processed foods"
    }
}
