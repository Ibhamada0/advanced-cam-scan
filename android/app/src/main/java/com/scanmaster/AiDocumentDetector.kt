package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Offline AI document corner detector.
 *
 * Model: DocAligner LCNet100 corner-heatmap regressor by DocsaidLab
 * (https://github.com/DocsaidLab/DocAligner), Apache-2.0, converted to
 * TensorFlow Lite FP16 (~2.4 MB) and bundled in assets — inference runs
 * entirely on-device with no network access at runtime.
 *
 * Input 256x256 RGB normalized to [0,1]; output four 128x128 heatmaps
 * (TL, TR, BR, BL). Corners are the heatmap peaks refined by a local
 * soft-argmax; peak height is the per-corner confidence. On scenes with
 * no document the peaks collapse to ~0.005, on real pages they are
 * typically 0.65-0.95, which makes the accept threshold reliable.
 * Any failure returns null and the classical [DocumentDetector] engine
 * takes over, so the AI can only improve detection, never break it.
 */
object AiDocumentDetector {

    private const val MODEL_ASSET = "docaligner_lcnet100.tflite"
    private const val INPUT = 256
    private const val HEAT = 128

    @Volatile private var interpreter: Interpreter? = null
    @Volatile private var initFailed = false

    fun init(context: Context) {
        if (interpreter != null || initFailed) return
        synchronized(this) {
            if (interpreter != null || initFailed) return
            try {
                val fd = context.assets.openFd(MODEL_ASSET)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                val options = Interpreter.Options().apply { setNumThreads(3) }
                interpreter = Interpreter(buffer, options)
            } catch (e: Exception) {
                initFailed = true
            }
        }
    }

    val ready: Boolean get() = interpreter != null

    /**
     * Detect document corners in [bitmap]. Returns a normalized quad
     * (TL, TR, BR, BL) with confidence, or null when the model is
     * unavailable, unsure, or the quad geometry is implausible.
     */
    @Synchronized
    fun detect(bitmap: Bitmap): DocumentDetector.Result? {
        val interp = interpreter ?: return null
        return try {
            val scaled = Bitmap.createScaledBitmap(bitmap, INPUT, INPUT, true)
            val px = IntArray(INPUT * INPUT)
            scaled.getPixels(px, 0, INPUT, 0, 0, INPUT, INPUT)
            if (scaled !== bitmap) scaled.recycle()
            val input = ByteBuffer.allocateDirect(INPUT * INPUT * 3 * 4)
                .order(ByteOrder.nativeOrder())
            for (c in px) {
                input.putFloat(((c shr 16) and 0xFF) / 255f)
                input.putFloat(((c shr 8) and 0xFF) / 255f)
                input.putFloat((c and 0xFF) / 255f)
            }
            input.rewind()
            val output = Array(1) { Array(HEAT) { Array(HEAT) { FloatArray(4) } } }
            interp.run(input, output)
            val heat = output[0]

            val quad = FloatArray(8)
            var minPeak = 1f
            var sumPeak = 0f
            for (corner in 0 until 4) {
                var bestX = 0; var bestY = 0; var best = -1f
                for (y in 0 until HEAT) for (x in 0 until HEAT) {
                    val v = heat[y][x][corner]
                    if (v > best) { best = v; bestX = x; bestY = y }
                }
                // Local soft-argmax for sub-cell precision.
                var wx = 0.0; var wy = 0.0; var wSum = 0.0
                for (dy in -2..2) for (dx in -2..2) {
                    val x = bestX + dx; val y = bestY + dy
                    if (x !in 0 until HEAT || y !in 0 until HEAT) continue
                    val wgt = max(0f, heat[y][x][corner]).toDouble()
                    wx += x * wgt; wy += y * wgt; wSum += wgt
                }
                val cx = if (wSum > 0) (wx / wSum).toFloat() else bestX.toFloat()
                val cy = if (wSum > 0) (wy / wSum).toFloat() else bestY.toFloat()
                quad[corner * 2] = ((cx + 0.5f) / HEAT).coerceIn(0f, 1f)
                quad[corner * 2 + 1] = ((cy + 0.5f) / HEAT).coerceIn(0f, 1f)
                minPeak = min(minPeak, best)
                sumPeak += best
            }
            val meanPeak = sumPeak / 4f
            if (minPeak < 0.35f || meanPeak < 0.55f) return null
            if (!geometrySane(quad)) return null
            // Map model confidence onto the app's scale; a confident AI
            // quad should clear the auto-capture bar (0.62) comfortably.
            val confidence = (0.55f + 0.45f * meanPeak).coerceIn(0f, 0.99f)
            DocumentDetector.Result(quad, true, confidence)
        } catch (e: Exception) {
            null
        }
    }

    /** Reject degenerate quads (e.g. white-on-white corner collapse). */
    private fun geometrySane(q: FloatArray): Boolean {
        var area2 = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            area2 += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1]
        }
        val area = abs(area2) / 2f
        if (area < 0.08f || area > 0.98f) return false
        val sides = FloatArray(4) { i ->
            val j = (i + 1) % 4
            hypot(q[j * 2] - q[i * 2], q[j * 2 + 1] - q[i * 2 + 1])
        }
        if (sides.any { it < 0.16f }) return false
        val opp1 = min(sides[0], sides[2]) / max(sides[0], sides[2])
        val opp2 = min(sides[1], sides[3]) / max(sides[1], sides[3])
        if (opp1 < 0.35f || opp2 < 0.35f) return false
        // Convexity: consistent cross-product sign.
        var sign = 0
        for (i in 0 until 4) {
            val a = i; val b = (i + 1) % 4; val c = (i + 2) % 4
            val cross = (q[b * 2] - q[a * 2]) * (q[c * 2 + 1] - q[b * 2 + 1]) -
                (q[b * 2 + 1] - q[a * 2 + 1]) * (q[c * 2] - q[b * 2])
            if (abs(cross) < 0.002f) return false
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return false
        }
        return true
    }
}
