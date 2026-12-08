package com.example.executorchllamademo

import java.util.Locale

data class PredictionDetail(
    val label: String,
    val confidence: Float,
    val nutrition: NutritionEntry?
)

object FoodPromptBuilder {
    const val LOW_CONFIDENCE_THRESHOLD = 0.40f
    const val NO_ENTRY_CONFIDENCE_THRESHOLD = 0.60f

    fun needsDescription(topDetail: PredictionDetail?): Boolean {
        if (topDetail == null) return true
        if (topDetail.confidence < LOW_CONFIDENCE_THRESHOLD) return true
        if (topDetail.nutrition == null && topDetail.confidence < NO_ENTRY_CONFIDENCE_THRESHOLD) return true
        return false
    }

    fun buildPrompt(topDetail: PredictionDetail): String {
        val label = topDetail.label.replace('_', ' ')
        return "Food: $label. Give one short, friendly tip about eating it in a balanced diet, in one sentence. Do not mention calories, fat, sugar, numbers, or whether it is healthy or unhealthy."
    }

    fun buildVerdict(topDetail: PredictionDetail): String {
        val foodName = formatFoodName(topDetail.label)
        val n = topDetail.nutrition ?: return "I don’t have nutrition data for this food."

        val highs = mutableListOf<String>()
        if (n.calories > 250) highs.add("high in calories")
        if (n.sugar != null && n.sugar > 15f) highs.add("high in sugar")
        if (n.fat > 17f) highs.add("high in fat")

        return if (highs.isNotEmpty()) {
            val highStr = when (highs.size) {
                1 -> highs[0]
                2 -> "${highs[0]} and ${highs[1]}"
                else -> "${highs[0]}, ${highs[1]} and ${highs[2]}"
            }
            "$foodName is $highStr, so it’s best enjoyed in small portions."
        } else {
            "$foodName looks fairly moderate, but portion size still matters."
        }
    }

    fun validateTip(rawTip: String): String? {
        val tip = rawTip.trim()
        if (tip.isEmpty()) return null

        // Must be one sentence (at most one terminal punctuation . ! ?)
        val terminalCount = tip.count { it == '.' || it == '!' || it == '?' }
        if (terminalCount > 1) return null

        // Under 25 words
        val words = tip.split(Regex("\\s+"))
        if (words.size >= 25) return null

        // No digits
        if (tip.any { it.isDigit() }) return null

        // Contains none of these words: low, healthy, unhealthy, calories, fat, sugar (case-insensitive)
        val forbidden = setOf("low", "healthy", "unhealthy", "calories", "fat", "sugar")
        val lowerWords = tip.lowercase(Locale.ROOT).split(Regex("\\W+"))
        if (lowerWords.any { it in forbidden }) return null

        return tip
    }

    private fun formatFoodName(label: String): String {
        val cleaned = label.replace('_', ' ').replace('/', ' ')
        return cleaned.split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ") { word ->
                word.lowercase(Locale.ROOT).replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString() }
            }
    }
}
