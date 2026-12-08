package com.example.executorchllamademo

import java.util.Locale

/**
 * Data class holding nutritional values per serving for a food item.
 */
data class NutritionInfo(
    val foodName: String,
    val servingSize: String,
    val calories: Int,
    val proteinG: Float,
    val carbsG: Float,
    val fatG: Float,
    val fiberG: Float? = null,
    val sugarG: Float? = null,
    val sodiumMg: Float? = null
) {
    /**
     * Formats the nutrition data as Markdown for chat responses and LLM prompts.
     */
    fun toMarkdown(confidencePct: Int? = null): String {
        val confidenceText = if (confidencePct != null) " (Confidence: $confidencePct%)" else ""
        val fiberText = fiberG?.let { "${it}g" } ?: "N/A"
        val sugarText = sugarG?.let { "${it}g" } ?: "N/A"
        val sodiumText = sodiumMg?.let { "${it.toInt()}mg" } ?: "N/A"

        return """
### 🥗 Nutritional Analysis for **$foodName**$confidenceText

* **Serving Size:** $servingSize

| Metric | Amount |
| :--- | :--- |
| **🔥 Calories** | **$calories kcal** |
| **🥩 Protein** | ${proteinG}g |
| **🌾 Carbohydrates** | ${carbsG}g |
| **🥑 Total Fat** | ${fatG}g |
| **🥦 Dietary Fiber** | $fiberText |
| **🍬 Sugars** | $sugarText |
| **🧂 Sodium** | $sodiumText |

> *Note: Nutritional values are estimated per average serving.*
        """.trimIndent()
    }
}

/**
 * Knowledge base and lookup utility for nutritional values.
 */
object NutritionProvider {

    private val nutritionDatabase = mapOf(
        "pizza" to NutritionInfo("Pizza", "1 slice (107g)", 285, 12f, 36f, 10f, 2.5f, 3.8f, 640f),
        "burger" to NutritionInfo("Burger / Cheeseburger", "1 burger (150g)", 354, 20f, 29f, 17f, 1.5f, 5f, 680f),
        "cheeseburger" to NutritionInfo("Cheeseburger", "1 burger (160g)", 380, 22f, 30f, 19f, 1.5f, 5.5f, 750f),
        "hamburger" to NutritionInfo("Hamburger", "1 burger (140g)", 320, 18f, 28f, 14f, 1.5f, 5f, 580f),
        "salad" to NutritionInfo("Salad", "1 bowl (200g)", 150, 4f, 10f, 11f, 3.5f, 4f, 320f),
        "caesar salad" to NutritionInfo("Caesar Salad", "1 bowl (200g)", 220, 7f, 9f, 18f, 2f, 2.5f, 460f),
        "taco" to NutritionInfo("Taco", "1 taco (100g)", 210, 9f, 20f, 10f, 3f, 1.5f, 390f),
        "burrito" to NutritionInfo("Burrito", "1 burrito (250g)", 490, 22f, 58f, 18f, 7f, 3f, 980f),
        "breakfast burrito" to NutritionInfo("Breakfast Burrito", "1 burrito (230g)", 460, 20f, 45f, 22f, 3f, 2.5f, 890f),
        "sandwich" to NutritionInfo("Sandwich", "1 sandwich (150g)", 300, 15f, 33f, 12f, 3f, 4f, 720f),
        "roast beef sandwich" to NutritionInfo("Roast Beef Sandwich", "1 sandwich (170g)", 360, 24f, 32f, 14f, 2f, 3.5f, 810f),
        "pastrami on rye" to NutritionInfo("Pastrami on Rye", "1 sandwich (200g)", 420, 28f, 34f, 18f, 3f, 3f, 1100f),
        "sushi" to NutritionInfo("Sushi Rolls", "6 pieces (200g)", 290, 9f, 54f, 3.5f, 2f, 6f, 580f),
        "steak" to NutritionInfo("Beef Steak", "1 steak (220g)", 460, 52f, 0f, 28f, 0f, 0f, 140f),
        "chicken" to NutritionInfo("Chicken", "1 portion (180g)", 330, 38f, 5f, 17f, 0f, 0.5f, 420f),
        "fried chicken" to NutritionInfo("Fried Chicken", "2 pieces (200g)", 480, 32f, 18f, 30f, 1f, 0f, 920f),
        "pasta" to NutritionInfo("Pasta", "1 plate (250g)", 380, 13f, 63f, 8f, 4f, 5f, 410f),
        "spaghetti" to NutritionInfo("Spaghetti Bolognese", "1 plate (300g)", 440, 22f, 55f, 14f, 4.5f, 7f, 680f),
        "ramen" to NutritionInfo("Ramen Noodle Soup", "1 bowl (400g)", 450, 16f, 56f, 18f, 3f, 4f, 1400f),
        "noodle" to NutritionInfo("Noodles", "1 bowl (250g)", 360, 12f, 54f, 10f, 2.5f, 3f, 780f),
        "rice" to NutritionInfo("Rice", "1 cup (158g)", 205, 4.2f, 45f, 0.4f, 0.6f, 0.1f, 2f),
        "fried rice" to NutritionInfo("Fried Rice", "1 plate (250g)", 410, 11f, 58f, 14f, 2.5f, 2f, 760f),
        "chahan" to NutritionInfo("Chahan (Fried Rice)", "1 plate (250g)", 400, 12f, 56f, 14f, 2f, 2f, 720f),
        "curry" to NutritionInfo("Curry", "1 serving (300g)", 420, 18f, 42f, 20f, 4f, 6f, 850f),
        "soup" to NutritionInfo("Soup", "1 bowl (250g)", 160, 8f, 18f, 6f, 2.5f, 4f, 690f),
        "pancake" to NutritionInfo("Pancakes", "3 pancakes (150g)", 350, 8f, 56f, 10f, 2f, 14f, 540f),
        "waffle" to NutritionInfo("Waffles", "2 waffles (140g)", 410, 9f, 49f, 20f, 2f, 13f, 510f),
        "donut" to NutritionInfo("Donut", "1 donut (60g)", 260, 3.5f, 31f, 14f, 1f, 15f, 210f),
        "cake" to NutritionInfo("Cake", "1 slice (120g)", 370, 4.5f, 53f, 16f, 1f, 35f, 320f),
        "pie" to NutritionInfo("Pie", "1 slice (135g)", 340, 3.5f, 44f, 17f, 2f, 22f, 310f),
        "apple pie" to NutritionInfo("Apple Pie", "1 slice (140g)", 320, 3f, 45f, 14f, 2.5f, 20f, 280f),
        "chiffon pie" to NutritionInfo("Chiffon Pie", "1 slice (125g)", 310, 4f, 38f, 16f, 1f, 24f, 260f),
        "black bottom pie" to NutritionInfo("Black Bottom Pie", "1 slice (130g)", 360, 5f, 42f, 19f, 1.5f, 28f, 290f),
        "ice cream" to NutritionInfo("Ice Cream", "1 scoop (100g)", 207, 3.5f, 24f, 11f, 0.7f, 21f, 80f),
        "fries" to NutritionInfo("French Fries", "1 medium order (117g)", 365, 4f, 48f, 17f, 4f, 0.5f, 240f),
        "french fries" to NutritionInfo("French Fries", "1 medium order (117g)", 365, 4f, 48f, 17f, 4f, 0.5f, 240f),
        "hot dog" to NutritionInfo("Hot Dog", "1 hot dog (100g)", 290, 10f, 24f, 17f, 1f, 4f, 810f),
        "sonoran hot dog" to NutritionInfo("Sonoran Hot Dog", "1 hot dog (140g)", 380, 14f, 32f, 22f, 2.5f, 5f, 950f),
        "porridge" to NutritionInfo("Porridge", "1 bowl (240g)", 160, 6f, 28f, 2.5f, 4f, 1f, 180f),
        "teochew porridge" to NutritionInfo("Teochew Porridge", "1 bowl (250g)", 150, 5f, 30f, 1.5f, 2f, 0.5f, 220f),
        "guacamole" to NutritionInfo("Aguachile / Guacamole", "1 serving (150g)", 240, 4f, 12f, 20f, 7f, 2f, 420f),
        "aguachile" to NutritionInfo("Aguachile", "1 bowl (200g)", 180, 22f, 8f, 6f, 1.5f, 2f, 680f),
        "dumpling" to NutritionInfo("Dumplings", "6 dumplings (180g)", 310, 12f, 38f, 12f, 2f, 3f, 640f),
        "sticky rice" to NutritionInfo("Mango Sticky Rice", "1 portion (200g)", 340, 5f, 62f, 8f, 2.5f, 26f, 110f),
        "mango sticky rice" to NutritionInfo("Mango Sticky Rice", "1 portion (200g)", 340, 5f, 62f, 8f, 2.5f, 26f, 110f)
    )

    /**
     * Looks up or estimates nutritional information for a given food label.
     */
    fun getNutritionForLabel(rawLabel: String): NutritionInfo {
        val cleanLabel = rawLabel.lowercase(Locale.ROOT).trim()

        // 1. Direct key match
        nutritionDatabase[cleanLabel]?.let { return it }

        // 2. Keyword/substring match
        for ((key, info) in nutritionDatabase) {
            if (cleanLabel.contains(key) || key.contains(cleanLabel)) {
                return info.copy(foodName = formatFoodTitle(rawLabel))
            }
        }

        // 3. Fallback estimator based on food label words
        val formattedTitle = formatFoodTitle(rawLabel)
        return when {
            cleanLabel.contains("pie") || cleanLabel.contains("cake") || cleanLabel.contains("sweet") || cleanLabel.contains("dessert") ->
                NutritionInfo(formattedTitle, "1 serving (120g)", 330, 4f, 46f, 15f, 1.5f, 26f, 280f)
            cleanLabel.contains("soup") || cleanLabel.contains("broth") || cleanLabel.contains("stew") || cleanLabel.contains("minestra") ->
                NutritionInfo(formattedTitle, "1 bowl (250g)", 180, 9f, 20f, 7f, 3f, 4f, 720f)
            cleanLabel.contains("rice") || cleanLabel.contains("biryani") || cleanLabel.contains("pilaf") ->
                NutritionInfo(formattedTitle, "1 portion (200g)", 320, 7f, 54f, 8f, 2f, 2f, 450f)
            cleanLabel.contains("chicken") || cleanLabel.contains("meat") || cleanLabel.contains("beef") || cleanLabel.contains("pork") || cleanLabel.contains("fish") ->
                NutritionInfo(formattedTitle, "1 portion (180g)", 380, 32f, 12f, 22f, 1f, 2f, 610f)
            cleanLabel.contains("bread") || cleanLabel.contains("roti") || cleanLabel.contains("toast") || cleanLabel.contains("bun") ->
                NutritionInfo(formattedTitle, "1 piece (80g)", 210, 6f, 38f, 4f, 2.5f, 4f, 340f)
            else ->
                NutritionInfo(formattedTitle, "1 standard serving (~150g)", 270, 11f, 32f, 11f, 2.5f, 4f, 480f)
        }
    }

    private fun formatFoodTitle(label: String): String {
        return label.replace('_', ' ')
            .replace('/', ' ')
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { word ->
                word.lowercase(Locale.ROOT).replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            }
    }
}
