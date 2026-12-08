/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 * All rights reserved.
 *
 * This source code is licensed under the BSD-style license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.example.executorchllamademo.ui.viewmodel
import com.example.executorchllamademo.FoodClassifier
import com.example.executorchllamademo.NutritionProvider
import com.example.executorchllamademo.NutritionInfo
import com.example.executorchllamademo.NutritionRepository
import com.example.executorchllamademo.NutritionEntry
import com.example.executorchllamademo.PredictionDetail
import com.example.executorchllamademo.FoodPromptBuilder
import com.example.executorchllamademo.AssessModelAccessor
import java.util.Locale
import android.graphics.BitmapFactory
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.example.executorchllamademo.BackendType
import com.example.executorchllamademo.AppSettings
import com.example.executorchllamademo.DemoSharedPreferences
import com.example.executorchllamademo.ETImage
import com.example.executorchllamademo.ETLogging
import com.example.executorchllamademo.Message
import com.example.executorchllamademo.MessageType
import com.example.executorchllamademo.ModelConfiguration
import com.example.executorchllamademo.ModelType
import com.example.executorchllamademo.ModelUtils
import com.example.executorchllamademo.PromptFormat
import com.example.executorchllamademo.ModuleSettings
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.InstanceCreator
import com.google.gson.reflect.TypeToken
import org.json.JSONException
import org.json.JSONObject
import org.pytorch.executorch.ExecutorchRuntimeException
import org.pytorch.executorch.extension.llm.LlmCallback
import org.pytorch.executorch.extension.llm.LlmModule
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Paths
import java.util.concurrent.Executor


class ChatViewModel(application: Application) : AndroidViewModel(application), LlmCallback, AssessModelAccessor {

    private val _messages = mutableStateListOf<Message>()
    val messages: List<Message> = _messages

data class FoodAnalysisResult(
    val imageUri: Uri,
    val details: List<PredictionDetail>
) {
    val predictions: List<FoodClassifier.Prediction>
        get() = details.map { FoodClassifier.Prediction(it.label, it.confidence) }
}

var isAnalyzingFood by mutableStateOf(false)
    private set

var foodAnalysisResult by mutableStateOf<FoodAnalysisResult?>(null)
    private set

var foodAnalysisError by mutableStateOf<String?>(null)
    private set

private var foodAnalysisRequestId = 0
private var waitingForFoodDescription = false

    var inputText by mutableStateOf("")
    override var isModelReady by mutableStateOf(false)
    override var isGenerating by mutableStateOf(false)
    var thinkMode by mutableStateOf(false)
    var showMediaSelector by mutableStateOf(false)
    var ramUsage by mutableStateOf("0 MB")
    var showMediaButtons by mutableStateOf(false)
    var supportsImageInput by mutableStateOf(false)
    var supportsAudioInput by mutableStateOf(false)

    // Thinking mode state: tracks whether we're inside a <think>...</think> block
    private var isInThinkingBlock = false

    private val _selectedImages = mutableStateListOf<Uri>()
    val selectedImages: List<Uri> = _selectedImages

    // Dialog states
    var showModelLoadErrorDialog by mutableStateOf(false)
    var modelLoadError by mutableStateOf("")

    // LoRA mode state
    var isLoraMode by mutableStateOf(false)
        private set
    var availableModels by mutableStateOf<List<ModelConfiguration>>(emptyList())
        private set
    var activeModelId by mutableStateOf("")
        private set

    // Map of loaded LlmModules by model ID for LoRA mode
    private val loadedModules = mutableMapOf<String, LlmModule>()

    private var module: LlmModule? = null
    private var resultMessage: Message? = null
    private val demoSharedPreferences = DemoSharedPreferences(application)
    private var currentSettingsFields = ModuleSettings()
    private var appSettings = AppSettings()
    private var promptID = 0
    private var sawStartHeaderId = false
    private var audioFileToPrefill: String? = null
    private var shouldAddSystemPrompt = true

    private val executor: Executor = Executors.newSingleThreadExecutor()
    private val contentResolver = application.contentResolver

    init {
        // Check for clear chat history flag BEFORE loading saved messages
        val moduleSettings = demoSharedPreferences.getModuleSettings()
        appSettings = demoSharedPreferences.getAppSettings()
        if (moduleSettings.isClearChatHistory) {
            // Clear the flag and don't load messages
            // Keep isLoadModel flag so model still loads in checkAndLoadSettings()
            demoSharedPreferences.removeExistingMessages()
            demoSharedPreferences.saveModuleSettings(moduleSettings.copy(isClearChatHistory = false))
            // Don't update currentSettingsFields here - let checkAndLoadSettings() handle it
            // so it detects the change and loads the model if needed
        } else {
            loadSavedMessages()
        }
    }

    private fun loadSavedMessages() {
        val appSettings = demoSharedPreferences.getAppSettings()
        // Only load saved messages if saveChatHistory is enabled
        if (!appSettings.saveChatHistory) {
            // Clear any existing saved messages since saving is disabled
            demoSharedPreferences.removeExistingMessages()
            return
        }

        val existingMsgJSON = demoSharedPreferences.getSavedMessages()
        if (existingMsgJSON.isNotEmpty()) {
            // Use InstanceCreator so that Gson calls the Message constructor (which
            // assigns default values like id = UUID). Without this, Gson uses
            // Unsafe.allocateInstance() and fields missing from old JSON become null.
            val gson = GsonBuilder()
                .registerTypeAdapter(Message::class.java, InstanceCreator<Message> {
                    Message("", false, MessageType.TEXT, 0)
                })
                .create()
            val type = object : TypeToken<ArrayList<Message>>() {}.type
            val savedMessages: ArrayList<Message>? = gson.fromJson(existingMsgJSON, type)
            savedMessages?.let {
                _messages.addAll(it)
                promptID = _messages.maxOfOrNull { msg -> msg.promptID }?.plus(1) ?: 0
            }
        }
    }

    fun saveMessages() {
        val appSettings = demoSharedPreferences.getAppSettings()
        // Only save messages if saveChatHistory is enabled
        if (appSettings.saveChatHistory) {
            demoSharedPreferences.addMessages(_messages.toList())
        } else {
            // Make sure no messages are persisted
            demoSharedPreferences.removeExistingMessages()
        }
    }

    private val systemPromptMessage = "To get started, select your desired model and tokenizer from the top right corner"

    fun checkAndLoadSettings() {
        val updatedSettingsFields = demoSharedPreferences.getModuleSettings()
        appSettings = demoSharedPreferences.getAppSettings()
        val isUpdated = currentSettingsFields != updatedSettingsFields
        val isLoadModel = updatedSettingsFields.isLoadModel

        // Update LoRA mode state
        isLoraMode = updatedSettingsFields.isLoraMode
        availableModels = updatedSettingsFields.models
        activeModelId = updatedSettingsFields.activeModelId

        if (isUpdated) {
            val settingsAfterClear = checkForClearChatHistory(updatedSettingsFields)

            if (isLoadModel) {
                // Update local copy BEFORE checking media capabilities
                val settingsWithLoadFlagCleared = settingsAfterClear.copy(isLoadModel = false)
                currentSettingsFields = settingsWithLoadFlagCleared
                demoSharedPreferences.saveModuleSettings(settingsWithLoadFlagCleared)

                // Update media capabilities after settings are updated
                setBackendMode(settingsAfterClear.backendType)

                if (isLoraMode && settingsAfterClear.hasModels()) {
                    // LoRA mode: Load all configured models
                    loadLoraModels(settingsAfterClear)
                } else {
                    // Legacy single-model mode
                    loadLocalModelAndParameters(
                        settingsAfterClear.modelFilePath,
                        settingsAfterClear.tokenizerFilePath,
                        settingsAfterClear.dataPath,
                        settingsAfterClear.temperature.toFloat()
                    )
                }
            } else {
                currentSettingsFields = settingsAfterClear.copy()
                // Update media capabilities after settings are updated
                setBackendMode(settingsAfterClear.backendType)
                if (module == null && loadedModules.isEmpty()) {
                    addSystemMessage(systemPromptMessage)
                }
            }
        } else {
            // Settings unchanged, but still update media capabilities for current settings
            setBackendMode(updatedSettingsFields.backendType)
            val modelPath = updatedSettingsFields.modelFilePath
            val tokenizerPath = updatedSettingsFields.tokenizerFilePath
            if (modelPath.isEmpty() || tokenizerPath.isEmpty()) {
                if (!isLoraMode || !updatedSettingsFields.hasModels()) {
                    addSystemMessage(systemPromptMessage)
                }
            }
        }
    }

    /**
     * Loads all models configured in LoRA mode.
     */
    private fun loadLoraModels(settings: ModuleSettings) {
        Thread {
            val sharedDataPath = settings.getEffectiveDataPath()
            
            // Build detailed loading message with args for each model
            val loadingDetails = StringBuilder("Loading ${settings.models.size} LoRA model(s):\n")
            settings.models.forEachIndexed { index, modelConfig ->
                if (modelConfig.isValid()) {
                    val dataFiles = mutableListOf<String>()
                    if (sharedDataPath.isNotEmpty()) {
                        dataFiles.add(sharedDataPath)
                    }
                    dataFiles.addAll(modelConfig.adapterFilePaths)
                    
                    loadingDetails.append("\n${index + 1}. ${modelConfig.displayName}\n")
                    loadingDetails.append("   PTE: ${modelConfig.modelFilePath.substringAfterLast('/')}\n")
                    loadingDetails.append("   Tokenizer: ${modelConfig.tokenizerFilePath.substringAfterLast('/')}\n")
                    loadingDetails.append("   Data files: ${if (dataFiles.isEmpty()) "none" else dataFiles.joinToString(", ") { it.substringAfterLast('/') }}\n")
                }
            }
            
            val modelLoadingMessage = Message(loadingDetails.toString(), false, MessageType.SYSTEM, 0)
            _messages.add(modelLoadingMessage)
            isModelReady = false

            var loadedCount = 0
            var firstLoadedModelId: String? = null

            for (modelConfig in settings.models) {
                if (!modelConfig.isValid()) continue

                try {
                    // Build dataFiles list: foundation PTD + adapter PTDs
                    val dataFiles = mutableListOf<String>()
                    if (sharedDataPath.isNotEmpty()) {
                        dataFiles.add(sharedDataPath)
                    }
                    dataFiles.addAll(modelConfig.adapterFilePaths)

                    val dataFilesLog = if (dataFiles.isEmpty()) "no data files" else dataFiles.joinToString(", ")
                    ETLogging.getInstance().log(
                        "LoRA: Loading model ${modelConfig.displayName} with tokenizer ${modelConfig.tokenizerFilePath}, data files: $dataFilesLog"
                    )

                    val runStartTime = System.currentTimeMillis()
                    val llmModule = LlmModule(
                        ModelUtils.getModelCategory(modelConfig.modelType, modelConfig.backendType),
                        modelConfig.modelFilePath,
                        modelConfig.tokenizerFilePath,
                        modelConfig.temperature.toFloat(),
                        dataFiles
                    )

                    llmModule.load()
                    val loadDuration = System.currentTimeMillis() - runStartTime

                    // Store in map
                    loadedModules[modelConfig.id] = llmModule
                    loadedCount++

                    if (firstLoadedModelId == null) {
                        firstLoadedModelId = modelConfig.id
                    }

                    ETLogging.getInstance().log(
                        "LoRA: Loaded ${modelConfig.displayName} in ${loadDuration.toFloat() / 1000} sec"
                    )
                } catch (e: ExecutorchRuntimeException) {
                    ETLogging.getInstance().log("LoRA: Failed to load ${modelConfig.displayName}: ${e.message}")
                    _messages.add(Message("Failed to load ${modelConfig.displayName}: ${e.message}", false, MessageType.SYSTEM, 0))
                }
            }

            _messages.remove(modelLoadingMessage)

            if (loadedCount > 0) {
                // Set the active module
                val activeId = if (settings.activeModelId.isNotEmpty() && loadedModules.containsKey(settings.activeModelId)) {
                    settings.activeModelId
                } else {
                    firstLoadedModelId ?: ""
                }

                activeModelId = activeId
                module = loadedModules[activeId]

                val activeModelName = settings.getModelById(activeId)?.displayName ?: "Unknown"
                _messages.add(Message(
                    "Successfully loaded $loadedCount model(s). Active: $activeModelName. Use the switch button to change models.",
                    false, MessageType.SYSTEM, 0
                ))
                isModelReady = true
            } else {
                _messages.add(Message("No models loaded. Please check your configuration.", false, MessageType.SYSTEM, 0))
                isModelReady = false
            }
        }.start()
    }

    /**
     * Switches to a different model in LoRA mode.
     * Creates a new LlmModule with the selected PTE and the same PTD.
     */
    fun switchToModel(modelId: String) {
        if (!isLoraMode) return
        if (isGenerating) {
            addSystemMessage("Cannot switch models while generating. Please wait or stop generation.")
            return
        }

        val modelConfig = currentSettingsFields.getModelById(modelId)
        if (modelConfig == null) {
            addSystemMessage("Model not found.")
            return
        }

        // Check if model is already loaded
        if (loadedModules.containsKey(modelId)) {
            // Just switch to the already loaded module
            module = loadedModules[modelId]
            activeModelId = modelId

            // Update settings with new active model
            currentSettingsFields = currentSettingsFields.setActiveModel(modelId)
            demoSharedPreferences.saveModuleSettings(currentSettingsFields)

            addSystemMessage("Switched to ${modelConfig.displayName}")
            ETLogging.getInstance().log("LoRA: Switched to already loaded model ${modelConfig.displayName}")
        } else {
            // Need to load the model first
            Thread {
                val sharedDataPath = currentSettingsFields.getEffectiveDataPath()
                addSystemMessage("Loading ${modelConfig.displayName}...")
                isModelReady = false

                try {
                    // Build dataFiles list: foundation PTD + adapter PTDs
                    val dataFiles = mutableListOf<String>()
                    if (sharedDataPath.isNotEmpty()) {
                        dataFiles.add(sharedDataPath)
                    }
                    dataFiles.addAll(modelConfig.adapterFilePaths)

                    val runStartTime = System.currentTimeMillis()
                    val llmModule = LlmModule(
                        ModelUtils.getModelCategory(modelConfig.modelType, modelConfig.backendType),
                        modelConfig.modelFilePath,
                        modelConfig.tokenizerFilePath,
                        modelConfig.temperature.toFloat(),
                        dataFiles
                    )

                    llmModule.load()
                    val loadDuration = System.currentTimeMillis() - runStartTime

                    // Store and switch
                    loadedModules[modelId] = llmModule
                    module = llmModule
                    activeModelId = modelId

                    // Update settings
                    currentSettingsFields = currentSettingsFields.setActiveModel(modelId)
                    demoSharedPreferences.saveModuleSettings(currentSettingsFields)

                    addSystemMessage("Switched to ${modelConfig.displayName} (loaded in ${loadDuration.toFloat() / 1000} sec)")
                    ETLogging.getInstance().log("LoRA: Loaded and switched to ${modelConfig.displayName} in ${loadDuration.toFloat() / 1000} sec")
                    isModelReady = true
                } catch (e: ExecutorchRuntimeException) {
                    addSystemMessage("Failed to load ${modelConfig.displayName}: ${e.message}")
                    ETLogging.getInstance().log("LoRA: Failed to load ${modelConfig.displayName}: ${e.message}")
                    isModelReady = loadedModules.isNotEmpty()
                }
            }.start()
        }
    }

    private fun setBackendMode(backendType: BackendType) {
        // Media buttons visibility depends on backend (MediaTek doesn't support media)
        val backendSupportsMedia = when (backendType) {
            BackendType.XNNPACK, BackendType.QUALCOMM, BackendType.VULKAN -> true
            BackendType.MEDIATEK -> false
        }
        updateMediaCapabilities(backendSupportsMedia)
    }

    private fun updateMediaCapabilities(backendSupportsMedia: Boolean) {
        // In LoRA mode, use foundation model type; otherwise use regular model type
        val modelType = if (currentSettingsFields.isLoraMode) {
            currentSettingsFields.foundationModelType
        } else {
            currentSettingsFields.modelType
        }
        
        supportsImageInput = backendSupportsMedia && modelType.supportsImage()
        supportsAudioInput = backendSupportsMedia && modelType.supportsAudio()
        showMediaButtons = supportsImageInput || supportsAudioInput
        ETLogging.getInstance().log("updateMediaCapabilities: modelType=$modelType, supportsImage=${modelType.supportsImage()}, supportsAudio=${modelType.supportsAudio()}, showMediaButtons=$showMediaButtons")
    }

    private fun getCapabilityDescription(modelType: ModelType): String {
        return when {
            modelType.supportsImage() && modelType.supportsAudio() ->
                "You can send text, images, or audio for inference."
            modelType.supportsImage() ->
                "You can send text or images for inference."
            modelType.supportsAudio() ->
                "You can send text or audio for inference."
            else ->
                "You can send text for inference."
        }
    }

    private fun checkForClearChatHistory(updatedSettingsFields: ModuleSettings): ModuleSettings {
        if (updatedSettingsFields.isClearChatHistory) {
            _messages.clear()
            demoSharedPreferences.removeExistingMessages()
            val clearedSettings = updatedSettingsFields.copy(isClearChatHistory = false)
            demoSharedPreferences.saveModuleSettings(clearedSettings)
            module?.resetContext()
            shouldAddSystemPrompt = true
            promptID = 0
            return clearedSettings
        }
        return updatedSettingsFields
    }

    private fun loadLocalModelAndParameters(
        modelFilePath: String,
        tokenizerFilePath: String,
        dataPath: String,
        temperature: Float
    ) {
        Thread {
            setLocalModel(modelFilePath, tokenizerFilePath, dataPath, temperature)
        }.start()
    }

    private fun setLocalModel(
        modelPath: String,
        tokenizerPath: String,
        dataPath: String,
        temperature: Float
    ) {
        val modelLoadingMessage = Message("Loading model...", false, MessageType.SYSTEM, 0)
        ETLogging.getInstance().log(
            "Loading model $modelPath with tokenizer $tokenizerPath data path $dataPath"
        )

        isModelReady = false
        _messages.add(modelLoadingMessage)

        val runStartTime = System.currentTimeMillis()
        module = if (dataPath.isEmpty()) {
            LlmModule(
                ModelUtils.getModelCategory(
                    currentSettingsFields.modelType,
                    currentSettingsFields.backendType
                ),
                modelPath,
                tokenizerPath,
                temperature
            )
        } else {
            LlmModule(
                ModelUtils.getModelCategory(
                    currentSettingsFields.modelType,
                    currentSettingsFields.backendType
                ),
                modelPath,
                tokenizerPath,
                temperature,
                dataPath
            )
        }

        var loadDuration = System.currentTimeMillis() - runStartTime
        var modelInfo: String

        var loadSuccess = false
        try {
            module?.load()
            val pteName = modelPath.substringAfterLast('/')
            val tokenizerName = tokenizerPath.substringAfterLast('/')
            val capabilityText = getCapabilityDescription(currentSettingsFields.modelType)
            modelInfo = "Successfully loaded model. $pteName and tokenizer $tokenizerName in ${loadDuration.toFloat() / 1000} sec. $capabilityText"

            if (currentSettingsFields.modelType == ModelType.LLAVA_1_5) {
                val llavaPresetPrompt = PromptFormat.getLlavaPresetPrompt()
                ETLogging.getInstance().log("Llava start prefill prompt: $llavaPresetPrompt")
                module?.prefillPrompt(llavaPresetPrompt)
                ETLogging.getInstance().log("Llava completes prefill prompt")
            }
            loadSuccess = true
        } catch (e: ExecutorchRuntimeException) {
            modelInfo = "Model load failure: ${e.message}"
            loadDuration = 0
            modelLoadError = modelInfo
            showModelLoadErrorDialog = true
        }

        val modelLoadedMessage = Message(modelInfo, false, MessageType.SYSTEM, 0)
        val modelLoggingInfo = "Model path: $modelPath\n" +
                "Tokenizer path: $tokenizerPath\n" +
                "Backend: ${currentSettingsFields.backendType}\n" +
                "ModelType: ${ModelUtils.getModelCategory(currentSettingsFields.modelType, currentSettingsFields.backendType)}\n" +
                "Temperature: $temperature\n" +
                "Model loaded time: $loadDuration ms"
        ETLogging.getInstance().log("Load complete. $modelLoggingInfo")

        isModelReady = loadSuccess
        _messages.remove(modelLoadingMessage)
        _messages.add(modelLoadedMessage)
    }

    fun updateMemoryUsage() {
        val context = getApplication<Application>()
        val memoryInfo = ActivityManager.MemoryInfo()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return
        activityManager.getMemoryInfo(memoryInfo)
        val totalMem = memoryInfo.totalMem / (1024 * 1024)
        val availableMem = memoryInfo.availMem / (1024 * 1024)
        val usedMem = totalMem - availableMem
        ramUsage = "${usedMem}MB"
    }

    fun toggleThinkMode() {
        thinkMode = !thinkMode
        val thinkingModeText = if (thinkMode) "on" else "off"
        _messages.add(Message("Thinking mode is $thinkingModeText", false, MessageType.SYSTEM, 0))
    }

    fun toggleMediaSelector() {
        showMediaSelector = !showMediaSelector
    }

    fun analyzeFoodImage(uri: Uri) {
        val requestId = ++foodAnalysisRequestId
        isAnalyzingFood = true
        foodAnalysisError = null

        viewModelScope.launch(Dispatchers.Default) {
            try {
                val bitmap = getApplication<Application>().contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                } ?: throw IllegalArgumentException("Unable to open selected image")

                val predictions = FoodClassifier(getApplication()).use { classifier ->
                    classifier.classify(bitmap, topK = 3)
                }
                bitmap.recycle()

                val nutritionRepo = NutritionRepository(getApplication())
                val details = predictions.map { prediction ->
                    PredictionDetail(
                        label = prediction.label,
                        confidence = prediction.confidence,
                        nutrition = nutritionRepo.getNutrition(prediction.label)
                    )
                }

                if (requestId == foodAnalysisRequestId) {
                    foodAnalysisResult = FoodAnalysisResult(uri, details)
                    isAnalyzingFood = false
                    Log.d("ChatViewModel", "Food classification result: ${details.map { "${it.label} (${(it.confidence * 100).toInt()}%)" }}")
                }
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Error analyzing food image: ${e.message}", e)
                if (requestId == foodAnalysisRequestId) {
                    foodAnalysisError = "Could not identify food: ${e.message}"
                    isAnalyzingFood = false
                }
            }
        }
    }

    fun addImage(uri: Uri) {
        if (_selectedImages.size < MAX_NUM_OF_IMAGES) {
            _selectedImages.add(uri)
            analyzeFoodImage(uri)
            prefillImageIfNeeded()
        }
    }

    fun removeImage(uri: Uri) {
        _selectedImages.remove(uri)
        if (_selectedImages.isEmpty()) {
            foodAnalysisResult = null
            isAnalyzingFood = false
            foodAnalysisError = null
        }
    }

    fun clearImages() {
        _selectedImages.clear()
        foodAnalysisResult = null
        isAnalyzingFood = false
        foodAnalysisError = null
    }

    fun setAudioFile(path: String) {
        audioFileToPrefill = path
        _messages.add(Message("Selected audio: $path", false, MessageType.SYSTEM, 0))
    }

    private fun prefillImageIfNeeded() {
        if (currentSettingsFields.modelType == ModelType.LLAVA_1_5 ||
            currentSettingsFields.modelType == ModelType.GEMMA_3
        ) {
            val processedImageList = getProcessedImagesForModel(_selectedImages)
            if (processedImageList.isNotEmpty()) {
                _messages.add(
                    Message("Starting image prefill.", false, MessageType.SYSTEM, 0)
                )
                executor.execute {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
                    ETLogging.getInstance().log("Starting runnable prefill image")
                    val img = processedImageList[0]
                    ETLogging.getInstance().log("Starting prefill image")
                    if (currentSettingsFields.modelType == ModelType.LLAVA_1_5) {
                        module?.prefillImages(
                            img.getInts(),
                            img.width,
                            img.height,
                            ModelUtils.VISION_MODEL_IMAGE_CHANNELS
                        )
                    } else if (currentSettingsFields.modelType == ModelType.GEMMA_3) {
                        val gemmaPreImagePrompt = PromptFormat.getGemmaPreImagePrompt()
                        ETLogging.getInstance().log("Gemma prefill pre-image prompt: $gemmaPreImagePrompt")
                        module?.prefillPrompt(gemmaPreImagePrompt)
                        module?.prefillImages(
                            img.getFloats(),
                            img.width,
                            img.height,
                            ModelUtils.VISION_MODEL_IMAGE_CHANNELS
                        )
                    }
                }
            }
        }
    }

    private fun getInputImageSideSize(): Int {
        return when (currentSettingsFields.modelType) {
            ModelType.LLAVA_1_5 -> 336
            ModelType.GEMMA_3 -> 896
            else -> throw IllegalArgumentException("Unsupported model type: ${currentSettingsFields.modelType}")
        }
    }

    private fun getProcessedImagesForModel(uris: List<Uri>): List<ETImage> {
        val imageList = mutableListOf<ETImage>()
        uris.forEach { uri ->
            imageList.add(ETImage(contentResolver, uri, getInputImageSideSize()))
        }
        return imageList
    }

    fun sendMessage() {
        val attachedImages = _selectedImages.toList()
        var rawPrompt = inputText.trim()

        if (rawPrompt.isEmpty() && attachedImages.isNotEmpty()) {
            rawPrompt = "What are the nutrition values for this food image?"
        }

        if (rawPrompt.isEmpty() && attachedImages.isEmpty()) return
        if (isGenerating) return

        if (waitingForFoodDescription && attachedImages.isEmpty()) {
            waitingForFoodDescription = false
            _messages.add(Message(rawPrompt, true, MessageType.TEXT, promptID))
            inputText = ""
            promptID++

            if (isModelReady && module != null) {
                val finalPrompt: String
                val contextPrompt = "Meal described by user: $rawPrompt. In 2 short sentences, give general healthy-eating advice about it. Do not mention any numbers."
                Log.d("FoodPrompt", contextPrompt)

                if (currentSettingsFields.modelType == ModelType.LLAVA_1_5) {
                    finalPrompt = PromptFormat.getLlavaMultimodalUserPrompt()
                        .replace(PromptFormat.USER_PLACEHOLDER, contextPrompt)
                } else if (currentSettingsFields.modelType == ModelType.GEMMA_3) {
                    finalPrompt = PromptFormat.getGemmaMultimodalUserPrompt()
                        .replace(PromptFormat.USER_PLACEHOLDER, contextPrompt)
                } else {
                    finalPrompt = (if (shouldAddSystemPrompt) currentSettingsFields.getFormattedSystemPrompt() else "") +
                            currentSettingsFields.getFormattedUserPrompt(contextPrompt, thinkMode)
                }
                shouldAddSystemPrompt = false

                resultMessage = Message("", false, MessageType.TEXT, promptID)
                isInThinkingBlock = false
                _messages.add(resultMessage!!)

                executor.execute {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
                    ETLogging.getInstance().log("starting runnable generate() for described food response")
                    isGenerating = true

                    val generateStartTime = System.currentTimeMillis()
                    module?.generate(finalPrompt, appSettings.maxSeqLen, this, false)

                    val generateDuration = System.currentTimeMillis() - generateStartTime
                    resultMessage?.let { msg ->
                        msg.totalGenerationTime = generateDuration
                        val index = _messages.indexOfLast { it === msg }
                        if (index >= 0) {
                            msg.appendText("\n\nThis is general guidance, not medical advice.")
                            val updated = msg.copy()
                            _messages[index] = updated
                            resultMessage = updated
                        }
                    }
                    isGenerating = false
                    ETLogging.getInstance().log("Inference completed")
                }
            }
            return
        }

        // Add selected images to chat
        for (imageURI in attachedImages) {
            _messages.add(Message(imageURI.toString(), true, MessageType.IMAGE, 0))
        }

        // Add user message
        _messages.add(Message(rawPrompt, true, MessageType.TEXT, promptID))
        inputText = ""

        // Food nutrition analysis for attached image
        val currentFoodResult = foodAnalysisResult
        val topDetail = currentFoodResult?.details?.firstOrNull()

        if (FoodPromptBuilder.needsDescription(topDetail)) {
            clearImages()
            showMediaSelector = false
            promptID++
            waitingForFoodDescription = true
            _messages.add(Message("I’m not sure what this food is. Please describe the meal in text, for example ‘rice with chicken curry’, and I’ll give guidance from that.", false, MessageType.TEXT, promptID))
            promptID++
            return
        }

        if (topDetail != null) {
            val confPct = (topDetail.confidence * 100).toInt()
            val foodName = topDetail.label.replace('_', ' ')
            val nutritionText = if (topDetail.nutrition != null) {
                val n = topDetail.nutrition
                val pCal = (n.calories * n.portionG / 100f).toInt()
                val pProt = String.format(Locale.ROOT, "%.1f", n.protein * n.portionG / 100f)
                val pCarbs = String.format(Locale.ROOT, "%.1f", n.carbs * n.portionG / 100f)
                val pFat = String.format(Locale.ROOT, "%.1f", n.fat * n.portionG / 100f)

                var text = "Detected food: $foodName ($confPct% sure)\nPer 100 g: ${n.calories} kcal, ${n.protein} g protein, ${n.carbs} g carbs, ${n.fat} g fat"
                if (n.fiber != null) text += ", ${n.fiber} g fiber"
                if (n.sugar != null) text += ", ${n.sugar} g sugar"
                if (n.sodiumMg != null) text += ", ${n.sodiumMg} mg sodium"
                text += ".\nTypical portion (${n.portionG} g): $pCal kcal, $pProt g protein, $pCarbs g carbs, $pFat g fat"

                val pFiber = n.fiber?.let { String.format(Locale.ROOT, "%.1f", it * n.portionG / 100f) }
                val pSugar = n.sugar?.let { String.format(Locale.ROOT, "%.1f", it * n.portionG / 100f) }
                val pSodium = n.sodiumMg?.let { String.format(Locale.ROOT, "%.1f", it * n.portionG / 100f) }
                if (pFiber != null) text += ", $pFiber g fiber"
                if (pSugar != null) text += ", $pSugar g sugar"
                if (pSodium != null) text += ", $pSodium mg sodium"
                text += "."
                text
            } else {
                "Detected food: $foodName ($confPct% sure)\nNutrition data not available for this food"
            }
            // Add nutrition card message into chat (built in Kotlin, not from Llama)
            _messages.add(Message(nutritionText, false, MessageType.TEXT, promptID))
        } else if (attachedImages.isNotEmpty()) {
            _messages.add(Message("Nutrition data not available for this food", false, MessageType.TEXT, promptID))
        }

        // Clear selected images after adding to chat
        clearImages()
        showMediaSelector = false
        promptID++

        // If LLM module is loaded and ready, also run ExecuTorch LLM inference for rich response
        if (isModelReady && module != null) {
            val finalPrompt: String
            val contextPrompt = if (topDetail != null) {
                FoodPromptBuilder.buildPrompt(topDetail)
            } else {
                rawPrompt.ifEmpty { "Is this a healthy meal?" }
            }

            Log.d("FoodPrompt", contextPrompt)

            if (currentSettingsFields.modelType == ModelType.LLAVA_1_5 && attachedImages.isNotEmpty()) {
                finalPrompt = PromptFormat.getLlavaMultimodalUserPrompt()
                    .replace(PromptFormat.USER_PLACEHOLDER, contextPrompt)
            } else if (currentSettingsFields.modelType == ModelType.GEMMA_3 && attachedImages.isNotEmpty()) {
                finalPrompt = PromptFormat.getGemmaMultimodalUserPrompt()
                    .replace(PromptFormat.USER_PLACEHOLDER, contextPrompt)
            } else {
                finalPrompt = (if (shouldAddSystemPrompt) currentSettingsFields.getFormattedSystemPrompt() else "") +
                        currentSettingsFields.getFormattedUserPrompt(contextPrompt, thinkMode)
            }
            shouldAddSystemPrompt = false

            resultMessage = Message("", false, MessageType.TEXT, promptID)
            isInThinkingBlock = false
            _messages.add(resultMessage!!)

            executor.execute {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_MORE_FAVORABLE)
                ETLogging.getInstance().log("starting runnable generate() for food response")
                isGenerating = true

                val generateStartTime = System.currentTimeMillis()
                if (ModelUtils.getModelCategory(
                        currentSettingsFields.modelType,
                        currentSettingsFields.backendType
                    ) == ModelUtils.VISION_MODEL
                ) {
                    if (currentSettingsFields.modelType == ModelType.VOXTRAL && audioFileToPrefill != null) {
                        prefillVoxtralAudio(audioFileToPrefill!!, finalPrompt)
                        audioFileToPrefill = null
                        ETLogging.getInstance().log("Running vision model inference.. prompt=(empty after audio prefill)")
                        module?.generate("", appSettings.maxSeqLen, this, false)
                    } else {
                        ETLogging.getInstance().log("Running vision model inference.. prompt=$finalPrompt")
                        module?.generate(finalPrompt, appSettings.maxSeqLen, this, false)
                    }
                } else if (currentSettingsFields.modelType == ModelType.LLAMA_GUARD_3) {
                    val llamaGuardPromptForClassification =
                        PromptFormat.getFormattedLlamaGuardPrompt(rawPrompt)
                    ETLogging.getInstance().log("Running inference.. prompt=$llamaGuardPromptForClassification")
                    module?.generate(
                        llamaGuardPromptForClassification,
                        llamaGuardPromptForClassification.length + 64,
                        this,
                        false
                    )
                } else {
                    ETLogging.getInstance().log("Running inference.. prompt=$finalPrompt")
                    module?.generate(finalPrompt, appSettings.maxSeqLen, this, false)
                }

                val generateDuration = System.currentTimeMillis() - generateStartTime
                resultMessage?.let { msg ->
                    msg.totalGenerationTime = generateDuration
                    val index = _messages.indexOfLast { it === msg }
                    if (index >= 0) {
                        if (currentFoodResult != null && topDetail != null) {
                            val verdict = FoodPromptBuilder.buildVerdict(topDetail)
                            val validTip = FoodPromptBuilder.validateTip(msg.text)
                            val combined = if (validTip != null) "$verdict $validTip" else verdict
                            msg.setText("$combined\n\nThis is general guidance, not medical advice.")
                        } else {
                            msg.appendText("\n\nThis is general guidance, not medical advice.")
                        }
                        val updated = msg.copy()
                        _messages[index] = updated
                        resultMessage = updated
                    }
                }
                isGenerating = false
                ETLogging.getInstance().log("Inference completed")
            }
        }
    }

    fun stopGeneration() {
        Log.i("ChatViewModel", "stopGeneration called")
        module?.stop()
    }

    override fun generateBlocking(prompt: String): String {
        val latch = java.util.concurrent.CountDownLatch(1)
        val sb = StringBuilder()
        var completed = false

        val callback = object : org.pytorch.executorch.extension.llm.LlmCallback {
            override fun onResult(result: String) {
                if (result == PromptFormat.getStopToken(currentSettingsFields.modelType)) {
                    module?.stop()
                    if (!completed) {
                        completed = true
                        latch.countDown()
                    }
                    return
                }
                val processed = PromptFormat.replaceSpecialToken(currentSettingsFields.modelType, result)
                if (processed != "<think>" && processed != "</think>") {
                    sb.append(processed)
                }
            }
        }

        isGenerating = true
        executor.execute {
            try {
                val finalPrompt = if (currentSettingsFields.modelType == ModelType.LLAMA_3 || currentSettingsFields.modelType == ModelType.QWEN_3 || currentSettingsFields.modelType == ModelType.GEMMA_3) {
                    (if (shouldAddSystemPrompt) currentSettingsFields.getFormattedSystemPrompt() else "") +
                            currentSettingsFields.getFormattedUserPrompt(prompt, thinkMode)
                } else {
                    prompt
                }
                shouldAddSystemPrompt = false
                module?.generate(finalPrompt, appSettings.maxSeqLen, callback, false)
            } catch (e: Exception) {
                Log.e("ChatViewModel", "Blocking generation error: ${e.message}", e)
            } finally {
                if (!completed) {
                    completed = true
                    latch.countDown()
                }
                isGenerating = false
            }
        }

        latch.await(60, java.util.concurrent.TimeUnit.SECONDS)
        return sb.toString().trim()
    }

    private fun prefillVoxtralAudio(audioFeaturePath: String, textPrompt: String) {
        try {
            val byteData = Files.readAllBytes(Paths.get(audioFeaturePath))
            val buffer = ByteBuffer.wrap(byteData).order(ByteOrder.LITTLE_ENDIAN)
            val floatCount = byteData.size / java.lang.Float.BYTES
            val floats = FloatArray(floatCount)

            for (i in 0 until floatCount) {
                floats[i] = buffer.float
            }
            val bins = 128
            val frames = 3000
            val batchSize = floatCount / (bins * frames)
            val preAudioPrompt = "<s>[INST][BEGIN_AUDIO]"
            val postAudioPrompt = "$textPrompt[/INST]"
            ETLogging.getInstance().log("Voxtral prefill pre-audio prompt: $preAudioPrompt")
            module?.prefillPrompt(preAudioPrompt)
            module?.prefillAudio(floats, batchSize, bins, frames)
            ETLogging.getInstance().log("Voxtral prefill post-audio prompt: $postAudioPrompt")
            module?.prefillPrompt(postAudioPrompt)
        } catch (e: IOException) {
            Log.e("AudioPrefill", "Audio file error")
        }
    }

    override fun onCleared() {
        super.onCleared()
    }

    fun dismissModelLoadErrorDialog() {
        showModelLoadErrorDialog = false
    }

    fun addSystemMessage(text: String) {
        if (!isDuplicateSystemMessage(text)) {
            _messages.add(Message(text, false, MessageType.SYSTEM, 0))
        }
    }

    private fun isDuplicateSystemMessage(text: String): Boolean {
        if (_messages.isEmpty()) return false
        val lastMessage = _messages.last()
        return lastMessage.messageType == MessageType.SYSTEM && text == lastMessage.text
    }

    // LlmCallback implementation
    override fun onResult(result: String) {
        var processedResult = result

        if (processedResult == PromptFormat.getStopToken(currentSettingsFields.modelType)) {
            module?.stop()
            return
        }

        // Thinking mode state machine: intercept <think> / </think> tags
        if (processedResult == "<think>") {
            isInThinkingBlock = true
            return
        }
        if (processedResult == "</think>") {
            isInThinkingBlock = false
            return
        }

        processedResult = PromptFormat.replaceSpecialToken(currentSettingsFields.modelType, processedResult)

        if (currentSettingsFields.modelType == ModelType.LLAMA_3 &&
            processedResult == "<|start_header_id|>"
        ) {
            sawStartHeaderId = true
        }
        if (currentSettingsFields.modelType == ModelType.LLAMA_3 &&
            processedResult == "<|end_header_id|>"
        ) {
            sawStartHeaderId = false
            return
        }
        if (sawStartHeaderId) {
            return
        }

        if (isInThinkingBlock) {
            // Skip leading newlines in thinking content
            val keepThinking = !(processedResult == "\n" || processedResult == "\n\n") ||
                    resultMessage?.thinkingContent?.isNotEmpty() == true
            if (keepThinking) {
                resultMessage?.appendThinkingText(processedResult)
            }
        } else {
            val keepResult = !(processedResult == "\n" || processedResult == "\n\n") ||
                    resultMessage?.text?.isNotEmpty() == true
            if (keepResult) {
                resultMessage?.appendText(processedResult)
            }
        }

        // Create a new Message reference to trigger recomposition under Compose strong
        // skipping mode, which compares unstable parameters by reference equality (===).
        val index = _messages.indexOfLast { it === resultMessage }
        if (index >= 0) {
            val updated = resultMessage!!.copy()
            _messages[index] = updated
            resultMessage = updated
        }
    }

    override fun onStats(stats: String) {
        resultMessage?.let { msg ->
            var tps = 0f
            try {
                val jsonObject = JSONObject(stats)
                val numGeneratedTokens = jsonObject.getInt("generated_tokens")
                val inferenceEndMs = jsonObject.getInt("inference_end_ms")
                val promptEvalEndMs = jsonObject.getInt("prompt_eval_end_ms")
                tps = numGeneratedTokens.toFloat() / (inferenceEndMs - promptEvalEndMs) * 1000
            } catch (e: JSONException) {
                Log.e("LLM", "Error parsing JSON: ${e.message}")
            }
            msg.tokensPerSecond = tps
            // Create a new reference to trigger recomposition under strong skipping mode
            val index = _messages.indexOfLast { it === msg }
            if (index >= 0) {
                val updated = msg.copy()
                _messages[index] = updated
                resultMessage = updated
            }
        }
    }

    companion object {
        private const val MAX_NUM_OF_IMAGES = 5
    }
}
