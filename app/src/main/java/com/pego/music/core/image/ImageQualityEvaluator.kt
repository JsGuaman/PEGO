package com.pego.music.core.image

import android.graphics.Bitmap
import com.pego.music.core.nativebridge.PegoRustCore
import org.json.JSONObject
import java.io.File
import kotlin.math.min

data class CoverQualityResult(
    val psnrDb: Double,
    val width: Int,
    val height: Int,
    val isAcceptable: Boolean
)

/**
 * Thin Kotlin facade backed by Rust `pego_core::image_quality` for pure-Rust
 * image decoding, downscale-reconstruct PSNR DSP, and cover quality gating.
 */
object ImageQualityEvaluator {

    const val MIN_ACCEPTABLE_PSNR_DB = 20.0
    private const val EVAL_SIZE = 256
    private const val DOWNSAMPLED_SIZE = 128

    fun computePsnr(referencePixels: IntArray, testPixels: IntArray): Double {
        require(referencePixels.size == testPixels.size) {
            "Pixel arrays must have equal length"
        }
        return PegoRustCore.nativeComputePsnr(referencePixels, testPixels)
    }

    fun evaluateBitmap(
        bitmap: Bitmap,
        minPsnrDb: Double = MIN_ACCEPTABLE_PSNR_DB
    ): CoverQualityResult {
        val width = bitmap.width
        val height = bitmap.height
        val minDim = min(width, height)

        val evalBitmap = Bitmap.createScaledBitmap(bitmap, EVAL_SIZE, EVAL_SIZE, true)
        val downBitmap = Bitmap.createScaledBitmap(evalBitmap, DOWNSAMPLED_SIZE, DOWNSAMPLED_SIZE, true)
        val reconstructed = Bitmap.createScaledBitmap(downBitmap, EVAL_SIZE, EVAL_SIZE, true)

        val evalPixels = IntArray(EVAL_SIZE * EVAL_SIZE)
        val reconPixels = IntArray(EVAL_SIZE * EVAL_SIZE)
        evalBitmap.getPixels(evalPixels, 0, EVAL_SIZE, 0, 0, EVAL_SIZE, EVAL_SIZE)
        reconstructed.getPixels(reconPixels, 0, EVAL_SIZE, 0, 0, EVAL_SIZE, EVAL_SIZE)

        if (evalBitmap !== bitmap) evalBitmap.recycle()
        downBitmap.recycle()
        reconstructed.recycle()

        val rawPsnr = computePsnr(evalPixels, reconPixels)
        val resolutionPenalty = if (minDim < 300) (300 - minDim) / 15.0 else 0.0
        val effectivePsnr = (rawPsnr - resolutionPenalty).coerceAtLeast(0.0)

        return CoverQualityResult(
            psnrDb = effectivePsnr,
            width = width,
            height = height,
            isAcceptable = effectivePsnr >= minPsnrDb && minDim >= 200
        )
    }

    fun evaluateFile(
        file: File,
        minPsnrDb: Double = MIN_ACCEPTABLE_PSNR_DB
    ): CoverQualityResult? {
        if (!file.exists() || file.length() == 0L) return null
        val jsonStr = PegoRustCore.nativeEvaluateCoverFileJson(file.absolutePath, minPsnrDb)
            ?: return null
        return runCatching {
            val obj = JSONObject(jsonStr)
            CoverQualityResult(
                psnrDb = obj.optDouble("psnrDb", 0.0),
                width = obj.optInt("width", 0),
                height = obj.optInt("height", 0),
                isAcceptable = obj.optBoolean("isAcceptable", false)
            )
        }.getOrNull()
    }
}
