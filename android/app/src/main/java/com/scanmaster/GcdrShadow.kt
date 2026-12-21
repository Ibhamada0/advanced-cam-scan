package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Optional AI shadow-removal / appearance-enhancement filter: GCDRNet
 * (Zhang et al., IEEE TAI 2023; upstream weights MIT, ONNX export from
 * sdcb/SimdGcdrNet, Apache-2.0). Two stages at fixed 768x1024 portrait:
 * GC-Net estimates a per-pixel illumination map, a division correction
 * follows, then DR-Net restores detail from [original; corrected].
 * Converted ONNX → TFLite, int8 weight-only quantization (5.6 MB total,
 * float32 I/O, standard ops only — no custom ops).
 *
 * On a synthetic shadowed document page this scored PSNR 34.3 dB against
 * the clean page vs 25.0 dB for the classic magicColor shadow filter.
 * It is an optional filter, not a replacement: the caller falls back to
 * the classic filter whenever this returns null.
 *
 * Models load lazily on first use — never at app launch. Every failure
 * returns null. Throwable, not Exception (native load failures are
 * Errors). No permissions, no network.
 */
object GcdrShadow {

    private const val W = 768
    private const val H = 1024
    private const val GC_ASSET = "gcdr_gc.tflite"
    private const val DR_ASSET = "gcdr_dr.tflite"

    private var appContext: Context? = null
    private val interpreters = HashMap<String, Interpreter?>()
    private val failed = HashSet<String>()

    fun init(context: Context) {
        try {
            appContext = context.applicationContext
        } catch (t: Throwable) {
        }
    }

    @Synchronized
    private fun interpreter(asset: String): Interpreter? {
        if (asset in failed) return null
        interpreters[asset]?.let { return it }
        val ctx = appContext ?: return null
        for (xnnpack in listOf(true, false)) {
            try {
                val fd = ctx.assets.openFd(asset)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                val options = Interpreter.Options().apply {
                    setNumThreads(4)
                    setUseXNNPACK(xnnpack)
                }
                val interp = Interpreter(buffer, options)
                interpreters[asset] = interp
                return interp
            } catch (t: Throwable) {
            }
        }
        failed.add(asset)
        return null
    }

    @Synchronized
    private fun dropInterpreter(asset: String) {
        try { interpreters.remove(asset)?.close() } catch (t: Throwable) {}
    }

    /** Run one model with one reload-and-retry; false on failure. */
    private fun runModel(asset: String, input: ByteBuffer, output: ByteBuffer): Boolean {
        val interp = interpreter(asset) ?: return false
        return try {
            input.rewind(); output.rewind()
            interp.run(input, output)
            true
        } catch (t: Throwable) {
            dropInterpreter(asset)
            val retry = interpreter(asset) ?: return false
            try {
                input.rewind(); output.rewind()
                retry.run(input, output)
                true
            } catch (t2: Throwable) {
                failed.add(asset)
                false
            }
        }
    }

    /**
     * Enhance [src]; [strength] 0..1 blends the AI result over the
     * original. Returns a new bitmap the same size as [src], or null on
     * any failure (caller falls back to the classic shadow filter).
     * Landscape pages are rotated to portrait for the fixed-shape model
     * and rotated back, so text orientation is preserved.
     */
    @Synchronized
    fun enhance(src: Bitmap, strength: Float = 1f): Bitmap? {
        return try {
            val s = strength.coerceIn(0f, 1f)
            if (s <= 0f || src.width < 16 || src.height < 16) return null
            val landscape = src.width > src.height
            val portrait = if (landscape) rotate(src, 90f) else src
            val enhancedPortrait = enhancePortrait(portrait)
            if (portrait !== src) portrait.recycle()
            if (enhancedPortrait == null) return null
            val enhanced = if (landscape) {
                val back = rotate(enhancedPortrait, -90f)
                enhancedPortrait.recycle()
                back
            } else enhancedPortrait
            if (s >= 0.999f) return enhanced
            val out = src.copy(Bitmap.Config.ARGB_8888, true) ?: run {
                enhanced.recycle()
                return null
            }
            val canvas = Canvas(out)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
                alpha = (s * 255f).toInt().coerceIn(0, 255)
            }
            canvas.drawBitmap(enhanced, null,
                android.graphics.Rect(0, 0, out.width, out.height), paint)
            enhanced.recycle()
            out
        } catch (t: Throwable) {
            null
        }
    }

    private fun rotate(src: Bitmap, degrees: Float): Bitmap {
        val m = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /** Fixed-shape pipeline; result scaled back to the portrait size. */
    private fun enhancePortrait(src: Bitmap): Bitmap? {
        val scaled = Bitmap.createScaledBitmap(src, W, H, true)
        val px = IntArray(W * H)
        scaled.getPixels(px, 0, W, 0, 0, W, H)
        if (scaled !== src) scaled.recycle()

        val input = ByteBuffer.allocateDirect(W * H * 3 * 4)
            .order(ByteOrder.nativeOrder())
        for (c in px) {
            input.putFloat(Color.red(c) / 255f)
            input.putFloat(Color.green(c) / 255f)
            input.putFloat(Color.blue(c) / 255f)
        }
        // GC-Net: illumination map.
        val gcOut = ByteBuffer.allocateDirect(W * H * 3 * 4)
            .order(ByteOrder.nativeOrder())
        if (!runModel(GC_ASSET, input, gcOut)) return null
        gcOut.rewind()
        val sm = FloatArray(W * H * 3)
        gcOut.asFloatBuffer().get(sm)
        input.rewind()
        val orig = FloatArray(W * H * 3)
        input.asFloatBuffer().get(orig)

        // DR-Net input: [original; clamp(original / illumination)].
        val drIn = ByteBuffer.allocateDirect(W * H * 6 * 4)
            .order(ByteOrder.nativeOrder())
        for (i in 0 until W * H) {
            for (c in 0..2) drIn.putFloat(orig[i * 3 + c])
            for (c in 0..2) {
                val v = orig[i * 3 + c] / max(sm[i * 3 + c], 1e-3f)
                drIn.putFloat(min(1f, max(0f, v)))
            }
        }
        val drOut = ByteBuffer.allocateDirect(W * H * 3 * 4)
            .order(ByteOrder.nativeOrder())
        if (!runModel(DR_ASSET, drIn, drOut)) return null
        drOut.rewind()
        val res = FloatArray(W * H * 3)
        drOut.asFloatBuffer().get(res)

        val outPx = IntArray(W * H)
        for (i in outPx.indices) {
            outPx[i] = Color.rgb(
                (res[i * 3] * 255f).toInt().coerceIn(0, 255),
                (res[i * 3 + 1] * 255f).toInt().coerceIn(0, 255),
                (res[i * 3 + 2] * 255f).toInt().coerceIn(0, 255)
            )
        }
        val small = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        small.setPixels(outPx, 0, W, 0, 0, W, H)
        if (src.width == W && src.height == H) return small
        val full = Bitmap.createScaledBitmap(small, src.width, src.height, true)
        small.recycle()
        return full
    }
}
