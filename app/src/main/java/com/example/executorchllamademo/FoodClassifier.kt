
package com.example.executorchllamademo

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import org.tensorflow.lite.Interpreter
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.min

/**
 * On-device food image classification using the bundled TFLite model.
 *
 * Call classify() off the main thread: inference can take noticeable time.
 */
class FoodClassifier(context: Context) : Closeable {

    data class Prediction(
        val label: String,
        val confidence: Float
    )

    private val appContext = context.applicationContext

    private val interpreter: Interpreter
    private val labels: List<String>

    init {
        val modelBuffer = loadModel(appContext, "food_classifier.tflite")
        interpreter = Interpreter(modelBuffer)

        labels = appContext.assets
            .open("probability-labels-en.txt")
            .bufferedReader(Charsets.UTF_8)
            .use { it.readLines() }

        require(interpreter.getInputTensor(0).shape().contentEquals(intArrayOf(1, 192, 192, 3))) {
            "Unexpected food model input shape"
        }
        require(interpreter.getOutputTensor(0).shape().contentEquals(intArrayOf(1, 2024))) {
            "Unexpected food model output shape"
        }
        require(labels.size == 2024) {
            "Expected 2024 labels, found ${labels.size}"
        }
    }

    /**
     * Classify an image Uri and return up to three predictions.
     */
    fun classify(uri: Uri, topK: Int = 3): List<Prediction> {
        val bitmap = appContext.contentResolver.openInputStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream)
        } ?: throw IllegalArgumentException("Unable to open selected image")

        return try {
            classify(bitmap, topK)
        } finally {
            bitmap.recycle()
        }
    }

    /**
     * Classify a bitmap. The model expects 192x192 RGB uint8 input.
     */
    fun classify(bitmap: Bitmap, topK: Int = 3): List<Prediction> {
        val resized = Bitmap.createScaledBitmap(bitmap, 192, 192, true)

        try {
            val input = ByteBuffer
                .allocateDirect(1 * 192 * 192 * 3)
                .order(ByteOrder.nativeOrder())

            val pixels = IntArray(192 * 192)
            resized.getPixels(pixels, 0, 192, 0, 0, 192, 192)

            for (pixel in pixels) {
                input.put(((pixel shr 16) and 0xFF).toByte()) // R
                input.put(((pixel shr 8) and 0xFF).toByte())  // G
                input.put((pixel and 0xFF).toByte())          // B
            }
            input.rewind()

            // Model output is quantized uint8 with scale 1/256 and zero point 0.
            val output = Array(1) { ByteArray(2024) }
            interpreter.run(input, output)

            return output[0]
                .mapIndexed { index, raw ->
                    val probability = (raw.toInt() and 0xFF) / 256.0f
                    Prediction(
                        label = labels[index],
                        confidence = probability
                    )
                }
                .filter {
                    it.label.isNotBlank() &&
                        it.label != "__background__" &&
                        !it.label.startsWith("/g/")
                }
                .sortedByDescending { it.confidence }
                .take(min(topK.coerceAtLeast(1), 10))
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
    }

    private fun loadModel(context: Context, filename: String): ByteBuffer {
        context.assets.openFd(filename).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).channel.use { channel ->
                return channel.map(
                    FileChannel.MapMode.READ_ONLY,
                    descriptor.startOffset,
                    descriptor.declaredLength
                )
            }
        }
    }

    override fun close() {
        interpreter.close()
    }
}
