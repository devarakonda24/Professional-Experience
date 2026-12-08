package com.example.executorchllamademo

import android.content.Context
import org.json.JSONArray

data class NutritionEntry(
    val name: String,
    val calories: Int,
    val protein: Float,
    val carbs: Float,
    val fat: Float,
    val fiber: Float? = null,
    val sugar: Float? = null,
    val sodiumMg: Float? = null,
    val portionG: Int
)

class NutritionRepository(context: Context) {
    private val entries = mutableListOf<NutritionEntry>()

    init {
        try {
            val jsonString = context.assets
                .open("nutrition.json")
                .bufferedReader(Charsets.UTF_8)
                .use { it.readText() }
            val jsonArray = JSONArray(jsonString)
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.getJSONObject(i)
                entries.add(
                    NutritionEntry(
                        name = obj.getString("name"),
                        calories = obj.getInt("calories"),
                        protein = obj.optDouble("protein", 0.0).toFloat(),
                        carbs = obj.optDouble("carbs", 0.0).toFloat(),
                        fat = obj.optDouble("fat", 0.0).toFloat(),
                        fiber = if (obj.has("fiber") && !obj.isNull("fiber")) obj.getDouble("fiber").toFloat() else null,
                        sugar = if (obj.has("sugar") && !obj.isNull("sugar")) obj.getDouble("sugar").toFloat() else null,
                        sodiumMg = if (obj.has("sodium_mg") && !obj.isNull("sodium_mg")) obj.getDouble("sodium_mg").toFloat() else null,
                        portionG = obj.getInt("portion_g")
                    )
                )
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    fun getAllEntries(): List<NutritionEntry> = entries

    fun getNutrition(label: String): NutritionEntry? {
        if (label.isBlank()) return null

        // 1. Exact case-insensitive match first
        entries.firstOrNull { it.name.equals(label, ignoreCase = true) }?.let {
            return it
        }

        // 2. Contains match second
        val lowerLabel = label.lowercase()
        entries.firstOrNull {
            it.name.lowercase().contains(lowerLabel) || lowerLabel.contains(it.name.lowercase())
        }?.let {
            return it
        }

        return null
    }
}
