package com.novaping.app

import android.content.Context
import android.graphics.Bitmap
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.novaping.app.gni.CodmPingSampleParser

/**
 * On-device Latin OCR for the small CODM ping crop.
 * The bundled model avoids a first-use model download during gameplay.
 */
class CodmPingOcrEngine(context: Context) : AutoCloseable {
    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    data class Outcome(
        val accepted: CodmPingSampleParser.Result.Accepted?,
        val rejectedReason: CodmPingSampleParser.RejectionReason?,
        val recognizedLines: List<String> = emptyList(),
        val lineConfidences: List<Float> = emptyList(),
        val failureMessage: String? = null
    )

    fun process(bitmap: Bitmap, callback: (Outcome) -> Unit) {
        val input = InputImage.fromBitmap(bitmap, 0)
        recognizer.process(input)
            .addOnSuccessListener { text ->
                val lines = text.textBlocks.flatMap { it.lines }
                val recognizedLines = lines.map { it.text }
                val lineConfidences = lines.map { it.confidence }
                var accepted: CodmPingSampleParser.Result.Accepted? = null
                var lastRejection = CodmPingSampleParser.RejectionReason.EMPTY_TEXT

                for (line in lines) {
                    when (val parsed = CodmPingSampleParser.parse(line.text, line.confidence)) {
                        is CodmPingSampleParser.Result.Accepted -> {
                            accepted = parsed
                            break
                        }
                        is CodmPingSampleParser.Result.Rejected -> lastRejection = parsed.reason
                    }
                }
                callback(
                    Outcome(
                        accepted = accepted,
                        rejectedReason = if (accepted == null) lastRejection else null,
                        recognizedLines = recognizedLines,
                        lineConfidences = lineConfidences
                    )
                )
            }
            .addOnFailureListener { error ->
                callback(
                    Outcome(
                        accepted = null,
                        rejectedReason = null,
                        failureMessage = error.message ?: error.javaClass.simpleName
                    )
                )
            }
            .addOnCompleteListener {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
    }

    override fun close() {
        recognizer.close()
    }
}
