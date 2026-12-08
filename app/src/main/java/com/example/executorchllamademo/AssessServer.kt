package com.example.executorchllamademo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

interface AssessModelAccessor {
    val isModelReady: Boolean
    val isGenerating: Boolean
    fun generateBlocking(prompt: String): String
}

class AndroidTempFileManager(private val cacheDir: File) : NanoHTTPD.TempFileManager {
    private val tempFiles = ArrayList<NanoHTTPD.TempFile>()

    init {
        if (!cacheDir.exists()) {
            cacheDir.mkdirs()
        }
    }

    override fun createTempFile(filenameHint: String?): NanoHTTPD.TempFile {
        val tempFile = NanoHTTPD.DefaultTempFile(cacheDir)
        tempFiles.add(tempFile)
        return tempFile
    }

    override fun clear() {
        for (file in tempFiles) {
            try {
                file.delete()
            } catch (ignored: Exception) {}
        }
        tempFiles.clear()
    }
}

class AndroidTempFileManagerFactory(private val cacheDir: File) : NanoHTTPD.TempFileManagerFactory {
    override fun create(): NanoHTTPD.TempFileManager {
        return AndroidTempFileManager(cacheDir)
    }
}

class AssessServer(
    private val context: Context,
    private val modelAccessor: AssessModelAccessor
) : NanoHTTPD("127.0.0.1", 8080) {

    init {
        setTempFileManagerFactory(AndroidTempFileManagerFactory(context.cacheDir))
    }

    override fun serve(session: IHTTPSession): Response {
        try {
            Log.i("AssessServer", "step: received")
            val uri = session.uri
            val method = session.method

            Log.i("AssessServer", "Request: $method $uri")

            if (uri == "/health" && method == Method.GET) {
                val json = JSONObject().apply {
                    put("status", "ok")
                    put("model_loaded", modelAccessor.isModelReady)
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", json.toString())
            }

            if (uri == "/describe" && method == Method.POST) {
                if (!modelAccessor.isModelReady) {
                    return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "application/json", "{\"error\":\"model_not_loaded\"}")
                }
                if (modelAccessor.isGenerating) {
                    return newFixedLengthResponse(Response.Status.TOO_MANY_REQUESTS, "application/json", "{\"error\":\"busy\"}")
                }

                val contentLength = session.headers["content-length"]?.toInt() ?: 0
                val bodyBytes = ByteArray(contentLength)
                var totalRead = 0
                while (totalRead < contentLength) {
                    val read = session.inputStream.read(bodyBytes, totalRead, contentLength - totalRead)
                    if (read <= 0) break
                    totalRead += read
                }
                val bodyString = String(bodyBytes, Charsets.UTF_8)
                val jsonReq = JSONObject(bodyString)
                val rawText = jsonReq.optString("text", "").trim()
                val trimmedText = if (rawText.length > 300) rawText.substring(0, 300) else rawText
                Log.i("AssessServer", "step: text parsed")

                // Safety first: urgent medical words
                val lowerText = trimmedText.lowercase(Locale.ROOT)
                val urgentKeywords = listOf("chest pain", "can't breathe", "overdose", "suicide", "severe allergic reaction", "fainting")
                val isUrgent = urgentKeywords.any { lowerText.contains(it) }
                Log.i("AssessServer", "step: urgent check")
                if (isUrgent) {
                    val jsonResponse = JSONObject().apply {
                        put("urgent", true)
                        put("reply", "This sounds like it may need urgent medical help. Please contact your local emergency services or a doctor now.")
                        put("disclaimer", "This is general guidance, not medical advice.")
                    }
                    return newFixedLengthResponse(Response.Status.OK, "application/json", jsonResponse.toString())
                }

                // Find foods from nutrition.json
                val nutritionRepo = NutritionRepository(context)
                val allEntries = nutritionRepo.getAllEntries()
                val sortedEntries = allEntries.sortedByDescending { it.name.length }
                val foundFoods = mutableListOf<String>()

                for (entry in sortedEntries) {
                    if (foundFoods.size >= 3) break
                    val entryNameLower = entry.name.lowercase(Locale.ROOT)
                    if (lowerText.contains(entryNameLower) || entryNameLower.contains(lowerText)) {
                        if (!foundFoods.contains(entry.name)) {
                            foundFoods.add(entry.name)
                        }
                    }
                }
                Log.i("AssessServer", "step: foods searched")

                val topFoodName = foundFoods.firstOrNull()
                val topNutrition = topFoodName?.let { nutritionRepo.getNutrition(it) }

                val verdict = if (topFoodName != null && topNutrition != null) {
                    val topDetail = PredictionDetail(topFoodName, 1.0f, topNutrition)
                    FoodPromptBuilder.buildVerdict(topDetail)
                } else {
                    "I don't have nutrition data for that meal, so here is general advice only."
                }

                // Medical condition or medicine check
                val conditionKeywords = listOf("diabetes", "blood pressure", "pregnant", "allergy", "medication", "kidney", "heart")
                val hasCondition = conditionKeywords.any { lowerText.contains(it) }
                val conditionNote = if (hasCondition) " For a medical condition, please check with a doctor or dietitian." else ""

                // Send Llama prompt for tip
                val prompt = "Meal: $trimmedText. Give one short, friendly tip about eating it in a balanced diet, in one sentence. Do not mention numbers, calories, fat, sugar, or whether it is healthy."
                Log.i("AssessServer", "step: llama started")
                val rawReply = modelAccessor.generateBlocking(prompt)
                val tip = FoodPromptBuilder.validateTip(rawReply)
                Log.i("AssessServer", "step: llama finished")

                val reply = verdict + conditionNote + (if (tip != null) " $tip" else "")

                val foodsFoundJson = JSONArray()
                foundFoods.forEach { food ->
                    foodsFoundJson.put(food)
                }

                val nutritionObj = if (topNutrition != null) {
                    JSONObject().apply {
                        put("name", topNutrition.name)
                        put("calories", topNutrition.calories.toDouble())
                        put("protein", topNutrition.protein.toDouble())
                        put("carbs", topNutrition.carbs.toDouble())
                        put("fat", topNutrition.fat.toDouble())
                        if (topNutrition.fiber != null) put("fiber", topNutrition.fiber.toDouble())
                        if (topNutrition.sugar != null) put("sugar", topNutrition.sugar.toDouble())
                        if (topNutrition.sodiumMg != null) put("sodium_mg", topNutrition.sodiumMg.toDouble())
                        put("portion_g", topNutrition.portionG.toDouble())
                    }
                } else {
                    JSONObject.NULL
                }

                val jsonResponse = JSONObject().apply {
                    put("foods_found", foodsFoundJson)
                    put("nutrition", nutritionObj)
                    put("reply", reply)
                    put("disclaimer", "This is general guidance, not medical advice.")
                    put("urgent", false)
                }
                return newFixedLengthResponse(Response.Status.OK, "application/json", jsonResponse.toString())
            }

            if (uri == "/assess" && method == Method.POST) {
                if (!modelAccessor.isModelReady) {
                    return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "application/json", "{\"error\":\"model_not_loaded\"}")
                }
                if (modelAccessor.isGenerating) {
                    return newFixedLengthResponse(Response.Status.TOO_MANY_REQUESTS, "application/json", "{\"error\":\"busy\"}")
                }

                val files = HashMap<String, String>()
                val bodyParams = HashMap<String, String>()
                try {
                    session.parseBody(files)
                    bodyParams.putAll(session.parms)
                } catch (e: Exception) {
                    Log.e("AssessServer", "Error parsing body: ${e.message}", e)
                    return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"error\":\"Invalid multipart body\"}")
                }

                var tempFile: File? = null
                var bitmap: Bitmap? = null
                try {
                    val uploadedFilePath = files["image"] ?: files["file"] ?: files.values.firstOrNull()
                    if (uploadedFilePath == null) {
                        return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"error\":\"Missing image file\"}")
                    }
                    val srcFile = File(uploadedFilePath)
                    tempFile = File.createTempFile("assess_", ".jpg", context.cacheDir)
                    srcFile.copyTo(tempFile, overwrite = true)
                    Log.i("AssessServer", "step: file saved")

                    // Decode with BitmapFactory.Options and inSampleSize so longest side is at most 1024 px
                    val options = BitmapFactory.Options().apply {
                        inJustDecodeBounds = true
                    }
                    BitmapFactory.decodeFile(tempFile.absolutePath, options)
                    var inSampleSize = 1
                    val height = options.outHeight
                    val width = options.outWidth
                    val maxDim = 1024
                    if (height > maxDim || width > maxDim) {
                        val halfHeight = height / 2
                        val halfWidth = width / 2
                        while ((halfHeight / inSampleSize) >= maxDim && (halfWidth / inSampleSize) >= maxDim) {
                            inSampleSize *= 2
                        }
                    }
                    options.inJustDecodeBounds = false
                    options.inSampleSize = inSampleSize
                    bitmap = BitmapFactory.decodeFile(tempFile.absolutePath, options)
                    if (bitmap == null) {
                        return newFixedLengthResponse(Response.Status.BAD_REQUEST, "application/json", "{\"error\":\"Invalid image\"}")
                    }
                    Log.i("AssessServer", "step: decoded")

                    val classifier = FoodClassifier(context)
                    val predictions = classifier.use { it.classify(bitmap, 3) }
                    val topPrediction = predictions.firstOrNull()
                    Log.i("AssessServer", "step: classified")

                    val nutritionRepo = NutritionRepository(context)
                    val topNutrition = topPrediction?.let { nutritionRepo.getNutrition(it.label) }
                    Log.i("AssessServer", "step: nutrition")

                    val foodsJson = JSONArray()
                    predictions.forEach { p ->
                        val obj = JSONObject()
                        obj.put("label", p.label)
                        obj.put("confidence", p.confidence.toDouble())
                        foodsJson.put(obj)
                    }

                    val topDetail = topPrediction?.let { PredictionDetail(it.label, it.confidence, topNutrition) }

                    if (FoodPromptBuilder.needsDescription(topDetail)) {
                        val jsonResponse = JSONObject().apply {
                            put("foods", foodsJson)
                            put("nutrition", JSONObject.NULL)
                            put("reply", "")
                            put("disclaimer", "This is general guidance, not medical advice.")
                            put("needs_description", true)
                        }
                        return newFixedLengthResponse(Response.Status.OK, "application/json", jsonResponse.toString())
                    }

                    val prompt = FoodPromptBuilder.buildPrompt(topDetail!!)

                    Log.i("AssessServer", "step: llama started")
                    val rawReply = modelAccessor.generateBlocking(prompt)
                    val tip = FoodPromptBuilder.validateTip(rawReply)
                    val verdict = FoodPromptBuilder.buildVerdict(topDetail)
                    val reply = if (tip != null) "$verdict $tip" else verdict
                    Log.i("AssessServer", "step: llama finished")

                    val nutritionObj = if (topNutrition != null) {
                        JSONObject().apply {
                            put("name", topNutrition.name)
                            put("calories", topNutrition.calories.toDouble())
                            put("protein", topNutrition.protein.toDouble())
                            put("carbs", topNutrition.carbs.toDouble())
                            put("fat", topNutrition.fat.toDouble())
                            if (topNutrition.fiber != null) put("fiber", topNutrition.fiber.toDouble())
                            if (topNutrition.sugar != null) put("sugar", topNutrition.sugar.toDouble())
                            if (topNutrition.sodiumMg != null) put("sodium_mg", topNutrition.sodiumMg.toDouble())
                            put("portion_g", topNutrition.portionG.toDouble())
                        }
                    } else {
                        JSONObject.NULL
                    }

                    val jsonResponse = JSONObject().apply {
                        put("foods", foodsJson)
                        put("nutrition", nutritionObj)
                        put("reply", reply)
                        put("disclaimer", "This is general guidance, not medical advice.")
                        put("needs_description", false)
                    }
                    return newFixedLengthResponse(Response.Status.OK, "application/json", jsonResponse.toString())

                } finally {
                    bitmap?.recycle()
                    tempFile?.delete()
                }
            }

            return newFixedLengthResponse(Response.Status.NOT_FOUND, "application/json", "{\"error\":\"Not found\"}")

        } catch (t: Throwable) {
            Log.e("AssessServer", "serve failed", t)
            return newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "application/json", "{\"error\":\"${t.message}\"}")
        }
    }
}
