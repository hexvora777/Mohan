package com.jarvis.assistant.screen

import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * ZARA AI — Screen OCR Manager
 * Uses Google ML Kit Text Recognition to detect and extract on-screen text
 * with bounding boxes, confidence, and line/word structures.
 */
object ZaraOCRManager {

    private const val TAG = "ZaraOCRManager"

    data class OcrElement(
        val text: String,
        val bounds: Rect,
        val center: Point,
        val confidence: Float = 1.0f
    )

    data class OcrResult(
        val fullText: String,
        val blocks: List<OcrElement>,
        val lineCount: Int,
        val durationMs: Long
    )

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognizeText(bitmap: Bitmap): OcrResult {
        val start = System.currentTimeMillis()
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            suspendCancellableCoroutine { continuation ->
                recognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        val elements = mutableListOf<OcrElement>()
                        val fullText = visionText.text

                        for (block in visionText.textBlocks) {
                            val rect = block.boundingBox ?: Rect()
                            elements.add(
                                OcrElement(
                                    text = block.text.trim(),
                                    bounds = rect,
                                    center = Point(rect.centerX(), rect.centerY())
                                )
                            )
                        }

                        val duration = System.currentTimeMillis() - start
                        Log.i(TAG, "OCR recognized ${elements.size} text blocks in ${duration}ms")
                        continuation.resume(
                            OcrResult(
                                fullText = fullText,
                                blocks = elements,
                                lineCount = visionText.textBlocks.sumOf { it.lines.size },
                                durationMs = duration
                            )
                        )
                    }
                    .addOnFailureListener { e ->
                        Log.w(TAG, "ML Kit OCR failed: ${e.message}")
                        continuation.resume(
                            OcrResult(
                                fullText = "",
                                blocks = emptyList(),
                                lineCount = 0,
                                durationMs = System.currentTimeMillis() - start
                            )
                        )
                    }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error running OCR: ${e.message}")
            OcrResult(
                fullText = "",
                blocks = emptyList(),
                lineCount = 0,
                durationMs = System.currentTimeMillis() - start
            )
        }
    }
}
