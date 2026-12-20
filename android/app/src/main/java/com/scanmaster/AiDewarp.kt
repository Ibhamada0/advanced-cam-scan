package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Offline AI document unwarping — UVDoc (PaddlePaddle/PaddleOCR,
 * Apache-2.0), graph cut to output its 45x31 deformation grid instead
 * of a resampled image, converted ONNX -> TFLite with dynamic-range
 * int8 weight quantization (~7.6 MB bundled asset). The grid is
 * bilinearly upsampled and applied to the full-resolution page here,
 * so text detail is preserved. Inference is entirely on-device.
 *
 * Lazy load on first dewarp use only — never at app launch. Any
 * failure (Throwable, including native load errors) returns null and
 * the caller keeps the original page.
 */
object AiDewarp {

    private const val ASSET = "uvdoc_grid_int8.tflite"
    private const val IN_W = 488
    private const val IN_H = 712
    private const val GRID_W = 31
    private const val GRID_H = 45

    private var appContext: Context? = null
    private var interpreter: Interpreter? = null
    private var failed = false

    fun init(context: Context) {
        try {
            appContext = context.applicationContext
        } catch (t: Throwable) {
        }
    }

    @Synchronized
    private fun interpreter(context: Context): Interpreter? {
        if (failed) return null
        interpreter?.let { return it }
        val ctx = appContext ?: context.applicationContext.also { appContext = it }
        for (kind in listOf("nnapi", "cpu")) {
            try {
                val fd = ctx.assets.openFd(ASSET)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                val options = Interpreter.Options().apply { setNumThreads(3) }
                if (kind == "nnapi") options.setUseNNAPI(true)
                val interp = Interpreter(buffer, options)
                interpreter = interp
                return interp
            } catch (t: Throwable) {
            }
        }
        failed = true
        return null
    }

    @Synchronized
    private fun dropInterpreter() {
        try { interpreter?.close() } catch (t: Throwable) {}
        interpreter = null
    }

    /**
     * Flatten a curved page. Returns a new bitmap the same size as
     * [src], or null when the model is unavailable or fails.
     */
    @Synchronized
    fun dewarp(context: Context, src: Bitmap): Bitmap? {
        var interp = interpreter(context) ?: return null
        return try {
            runDewarp(interp, src)
        } catch (t: Throwable) {
            // Delegate op failure at run time: rebuild on plain CPU once.
            dropInterpreter()
            try {
                val ctx = appContext ?: context.applicationContext
                val fd = ctx.assets.openFd(ASSET)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                interp = Interpreter(buffer, Interpreter.Options().apply { setNumThreads(3) })
                interpreter = interp
                runDewarp(interp, src)
            } catch (t2: Throwable) {
                failed = true
                null
            }
        }
    }

    private fun runDewarp(interp: Interpreter, src: Bitmap): Bitmap? {
        val scaled = Bitmap.createScaledBitmap(src, IN_W, IN_H, true)
        val px = IntArray(IN_W * IN_H)
        scaled.getPixels(px, 0, IN_W, 0, 0, IN_W, IN_H)
        if (scaled !== src) scaled.recycle()
        val input = ByteBuffer.allocateDirect(IN_W * IN_H * 3 * 4)
            .order(ByteOrder.nativeOrder())
        for (c in px) {
            input.putFloat(((c shr 16) and 0xFF) / 255f)
            input.putFloat(((c shr 8) and 0xFF) / 255f)
            input.putFloat((c and 0xFF) / 255f)
        }
        input.rewind()
        // NHWC grid [1][45][31][2], coordinates in [-1, 1] (align_corners).
        val output = Array(1) { Array(GRID_H) { Array(GRID_W) { FloatArray(2) } } }
        interp.run(input, output)
        val grid = output[0]

        // Sanity: a real page grid spans most of the frame and stays in
        // range; degenerate output keeps the original page untouched.
        var minX = 1f; var maxX = -1f; var minY = 1f; var maxY = -1f
        for (y in 0 until GRID_H) for (x in 0 until GRID_W) {
            val gx = grid[y][x][0]; val gy = grid[y][x][1]
            if (gx.isNaN() || gy.isNaN()) return null
            minX = min(minX, gx); maxX = max(maxX, gx)
            minY = min(minY, gy); maxY = max(maxY, gy)
        }
        if (maxX - minX < 0.5f || maxY - minY < 0.5f) return null
        if (minX < -1.2f || maxX > 1.2f || minY < -1.2f || maxY > 1.2f) return null

        val w = src.width
        val h = src.height
        val srcPx = IntArray(w * h)
        src.getPixels(srcPx, 0, w, 0, 0, w, h)
        val outPx = IntArray(w * h)
        // Bilinear remap: upsample the 45x31 grid on the fly per pixel.
        for (y in 0 until h) {
            val gyPos = if (h > 1) y.toFloat() / (h - 1) * (GRID_H - 1) else 0f
            val gy0 = floor(gyPos).toInt().coerceIn(0, GRID_H - 1)
            val gy1 = min(gy0 + 1, GRID_H - 1)
            val wy = gyPos - gy0
            for (x in 0 until w) {
                val gxPos = if (w > 1) x.toFloat() / (w - 1) * (GRID_W - 1) else 0f
                val gx0 = floor(gxPos).toInt().coerceIn(0, GRID_W - 1)
                val gx1 = min(gx0 + 1, GRID_W - 1)
                val wx = gxPos - gx0
                val gx = (grid[gy0][gx0][0] * (1 - wy) * (1 - wx) +
                    grid[gy0][gx1][0] * (1 - wy) * wx +
                    grid[gy1][gx0][0] * wy * (1 - wx) +
                    grid[gy1][gx1][0] * wy * wx)
                val gy = (grid[gy0][gx0][1] * (1 - wy) * (1 - wx) +
                    grid[gy0][gx1][1] * (1 - wy) * wx +
                    grid[gy1][gx0][1] * wy * (1 - wx) +
                    grid[gy1][gx1][1] * wy * wx)
                val sx = ((gx + 1f) / 2f * (w - 1)).coerceIn(0f, (w - 1).toFloat())
                val sy = ((gy + 1f) / 2f * (h - 1)).coerceIn(0f, (h - 1).toFloat())
                val x0 = floor(sx).toInt()
                val y0 = floor(sy).toInt()
                val x1 = min(x0 + 1, w - 1)
                val y1 = min(y0 + 1, h - 1)
                val fx = sx - x0
                val fy = sy - y0
                val c00 = srcPx[y0 * w + x0]
                val c10 = srcPx[y0 * w + x1]
                val c01 = srcPx[y1 * w + x0]
                val c11 = srcPx[y1 * w + x1]
                fun chan(shift: Int): Int {
                    val v = ((c00 shr shift) and 0xFF) * (1 - fy) * (1 - fx) +
                        ((c10 shr shift) and 0xFF) * (1 - fy) * fx +
                        ((c01 shr shift) and 0xFF) * fy * (1 - fx) +
                        ((c11 shr shift) and 0xFF) * fy * fx
                    return v.toInt().coerceIn(0, 255)
                }
                outPx[y * w + x] = Color.rgb(chan(16), chan(8), chan(0))
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(outPx, 0, w, 0, 0, w, h)
        return out
    }
}
