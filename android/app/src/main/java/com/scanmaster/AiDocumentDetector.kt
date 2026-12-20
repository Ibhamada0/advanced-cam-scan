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
 * Offline AI document corner detectors — three DocAligner models by
 * DocsaidLab (https://github.com/DocsaidLab/DocAligner), Apache-2.0,
 * converted to TensorFlow Lite and bundled in assets. Inference runs
 * entirely on-device with no network access at runtime.
 *
 * Each model does the task it is best at, chosen by the user's AI mode
 * (Settings → نماذج الذكاء الاصطناعي):
 *  - LCNet100 (~2.4 MB FP16): fastest, live outline in auto/fast modes.
 *  - FastViT-T8 (~3.6 MB INT8): balanced live outline.
 *  - FastViT-SA24 (~25 MB mixed INT8/FP32): strongest (SmartDoc JI
 *    0.9937), final capture/import crop, and live outline in max mode.
 * Final detection cascades SA24 → T8 → LC100 by confidence, then the
 * classical [DocumentDetector] engine, so a model unsure on one scene
 * is covered by the next. Any failure returns null.
 *
 * Input 256x256 RGB normalized to [0,1]; output four 128x128 heatmaps
 * (TL, TR, BR, BL). Corners are heatmap peaks refined by local
 * soft-argmax; peak height is per-corner confidence (no-document
 * scenes collapse to ~0.005-0.09, real pages are typically 0.65-0.95).
 */
object AiDocumentDetector {

    enum class Model(val asset: String) {
        LC100("docaligner_lcnet100.tflite"),
        T8("docaligner_fastvit_t8.tflite"),
        SA24("docaligner_fastvit_sa24.tflite")
    }

    /** auto = LC100 live + SA24 final; fast = LC100 only;
     *  balanced = T8 live + SA24 final; max = SA24 everywhere. */
    @Volatile var mode: String = "auto"
        private set

    private const val INPUT = 256
    private const val HEAT = 128
    private const val PREFS = "advancedcamscan.ai"
    private const val KEY_MODE = "ai_mode"

    private var appContext: Context? = null
    private val interpreters = HashMap<Model, Interpreter?>()
    private val failed = HashSet<Model>()

    /**
     * Lightweight startup hook: stores the context and saved mode only.
     * Models load lazily on first camera/crop use — never at app launch.
     * (v4.4.0 warmed a model with the GPU delegate at startup and crashed
     * on launch; a native delegate failure must never kill the app.)
     */
    fun init(context: Context) {
        try {
            appContext = context.applicationContext
            mode = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_MODE, "auto") ?: "auto"
        } catch (t: Throwable) {
            // AI is optional; the classical engine covers everything.
        }
    }

    fun setMode(context: Context, newMode: String) {
        mode = if (newMode in listOf("auto", "fast", "balanced", "max")) newMode else "auto"
        try {
            appContext = context.applicationContext
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_MODE, mode).apply()
        } catch (t: Throwable) {
        }
        // No warm-up: the newly selected model loads lazily on next use.
    }

    private fun liveModel(): Model = when (mode) {
        "balanced" -> Model.T8
        "max" -> Model.SA24
        else -> Model.LC100
    }

    private fun finalCascade(): List<Model> = when (mode) {
        "fast" -> listOf(Model.LC100)
        else -> listOf(Model.SA24, Model.T8, Model.LC100)
    }

    @Synchronized
    private fun interpreter(model: Model): Interpreter? {
        if (model in failed) return null
        interpreters[model]?.let { return it }
        val ctx = appContext ?: return null
        // Delegate chain: NNAPI → CPU (GPU delegate removed in v4.4.1:
        // its native load crashed the app on launch). Creation can
        // succeed while an op still fails at run time; detect()
        // retries on CPU then. Throwable, not Exception: native load
        // failures surface as UnsatisfiedLinkError (an Error).
        for (kind in listOf("nnapi", "cpu")) {
            try {
                val fd = ctx.assets.openFd(model.asset)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                val options = Interpreter.Options().apply { setNumThreads(3) }
                if (kind == "nnapi") {
                    options.setUseNNAPI(true)
                }
                val interp = Interpreter(buffer, options)
                interpreters[model] = interp
                return interp
            } catch (t: Throwable) {
            }
        }
        failed.add(model)
        return null
    }

    @Synchronized
    private fun dropInterpreter(model: Model) {
        try { interpreters.remove(model)?.close() } catch (t: Throwable) {}
    }

    /** Live-outline detection with the mode's live model. */
    fun detectLive(bitmap: Bitmap): DocumentDetector.Result? =
        detect(bitmap, liveModel())

    /** Final capture/import detection: cascade by confidence. */
    fun detectFinal(bitmap: Bitmap): DocumentDetector.Result? {
        var best: DocumentDetector.Result? = null
        for (model in finalCascade()) {
            val r = detect(bitmap, model) ?: continue
            if (best == null || r.confidence > best.confidence) best = r
            if (r.confidence >= 0.92f) break
        }
        return best
    }

    @Synchronized
    fun detect(bitmap: Bitmap, model: Model): DocumentDetector.Result? {
        var interp = interpreter(model) ?: return null
        return try {
            runModel(interp, bitmap)
        } catch (t: Throwable) {
            // Delegate op failure at run time: rebuild on plain CPU once.
            dropInterpreter(model)
            try {
                val ctx = appContext ?: return null
                val fd = ctx.assets.openFd(model.asset)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                interp = Interpreter(buffer, Interpreter.Options().apply { setNumThreads(3) })
                interpreters[model] = interp
                runModel(interp, bitmap)
            } catch (t2: Throwable) {
                failed.add(model)
                null
            }
        }
    }

    private fun runModel(interp: Interpreter, bitmap: Bitmap): DocumentDetector.Result? {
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
        return DocumentDetector.Result(quad, true, confidence)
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
