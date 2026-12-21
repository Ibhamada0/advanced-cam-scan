package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Offline AI document unwarping.
 *
 * Primary model: AADD (Axis-Aligned Document Dewarping, AAAI 2026,
 * github.com/chaoyunwang/AADD, MIT License). It keeps the UVDoc
 * fully-convolutional architecture and 45x31 backward-mapping grid,
 * retrained with an axis-aligned geometric constraint loss. The
 * official `aadd_full.onnx` export (Hugging Face Chao-Yun/AADD,
 * SHA256 4147438c382a5a97199dfb54e9fa4782d903c0f3840899a06c49ae001946ec1e,
 * matching the hash published in the repo's checkpoints/README.md)
 * was converted ONNX -> TFLite (onnx2tf flatbuffer_direct) with
 * dynamic-range int8 weight quantization (~7.6 MB bundled asset
 * `aadd_grid_int8.tflite`, SHA256
 * 327fd02b5fc383cb23fb3e3e9ea90db6adfd89d2b33aee1a8e0ca5fb5ab0c082).
 * Input is RGB 488x712 scaled to [0,1]; output is the NHWC grid
 * [1][45][31][2] in [-1,1] (align_corners), bilinearly upsampled and
 * applied to the full-resolution page here so text detail is kept.
 *
 * When the first grid shows the page is tilted, one axis-alignment
 * preprocessing (AP) pass from the paper (Sec. 3.3) is applied: the
 * page is rotated so its minimum-area bounding box is axis-aligned,
 * cropped with a 3% margin, re-run through AADD, and the refined
 * grid is mapped back to original coordinates. Any AP failure keeps
 * the first-pass grid.
 *
 * Fallback model: the previous UVDoc grid model (PaddleOCR,
 * Apache-2.0, `uvdoc_grid_int8.tflite`), used only if AADD cannot
 * load or produce a sane grid.
 *
 * Lazy load on first dewarp use only — never at app launch. Any
 * failure (Throwable, including native load errors) returns null and
 * the caller keeps the original page.
 */
object AiDewarp {

    private const val ASSET_AADD = "aadd_grid_int8.tflite"
    private const val ASSET_UVDOC = "uvdoc_grid_int8.tflite"
    private const val IN_W = 488
    private const val IN_H = 712
    private const val GRID_W = 31
    private const val GRID_H = 45
    private const val AP_MARGIN = 0.03
    private const val AP_MIN_ANGLE_DEG = 1.5

    private var appContext: Context? = null

    private class ModelState {
        var interpreter: Interpreter? = null
        var failed = false
        var cpuOnly = false
    }

    private val aaddState = ModelState()
    private val uvdocState = ModelState()

    fun init(context: Context) {
        try {
            appContext = context.applicationContext
        } catch (t: Throwable) {
        }
    }

    private fun loadInterpreter(context: Context, asset: String, useNnapi: Boolean): Interpreter? {
        return try {
            val ctx = appContext ?: context.applicationContext.also { appContext = it }
            val fd = ctx.assets.openFd(asset)
            val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
            )
            val options = Interpreter.Options().apply { setNumThreads(3) }
            if (useNnapi) options.setUseNNAPI(true)
            Interpreter(buffer, options)
        } catch (t: Throwable) {
            null
        }
    }

    @Synchronized
    private fun interpreter(context: Context, asset: String, state: ModelState): Interpreter? {
        if (state.failed) return null
        state.interpreter?.let { return it }
        val kinds = if (state.cpuOnly) listOf(false) else listOf(true, false)
        for (nnapi in kinds) {
            val interp = loadInterpreter(context, asset, nnapi)
            if (interp != null) {
                state.interpreter = interp
                return interp
            }
        }
        state.failed = true
        return null
    }

    @Synchronized
    private fun dropInterpreter(state: ModelState) {
        try { state.interpreter?.close() } catch (t: Throwable) {}
        state.interpreter = null
    }

    /**
     * Flatten a curved page. Returns a new bitmap the same size as
     * [src], or null when no model is available or all fail.
     */
    @Synchronized
    fun dewarp(context: Context, src: Bitmap): Bitmap? {
        try {
            dewarpWith(context, src, ASSET_AADD, aaddState, useAp = true)?.let { return it }
        } catch (t: Throwable) {
        }
        return try {
            dewarpWith(context, src, ASSET_UVDOC, uvdocState, useAp = false)
        } catch (t: Throwable) {
            null
        }
    }

    private fun dewarpWith(
        context: Context,
        src: Bitmap,
        asset: String,
        state: ModelState,
        useAp: Boolean
    ): Bitmap? {
        var interp = interpreter(context, asset, state) ?: return null
        return try {
            runDewarp(interp, src, useAp)
        } catch (t: Throwable) {
            // Delegate op failure at run time: rebuild on plain CPU once.
            dropInterpreter(state)
            state.cpuOnly = true
            interp = loadInterpreter(context, asset, useNnapi = false) ?: return null
            state.interpreter = interp
            try {
                runDewarp(interp, src, useAp)
            } catch (t2: Throwable) {
                // Transient (e.g. OOM on a huge page): do not mark the
                // model permanently failed; next attempt may succeed.
                dropInterpreter(state)
                null
            }
        }
    }

    private fun runDewarp(interp: Interpreter, src: Bitmap, useAp: Boolean): Bitmap? {
        var grid = predictGrid(interp, src) ?: return null
        if (useAp) {
            try {
                apRefine(interp, src, grid)?.let { refined ->
                    if (isSane(refined)) grid = refined
                }
            } catch (t: Throwable) {
                // Keep the first-pass grid.
            }
        }
        return remap(src, grid)
    }

    /** Grid as FloatArray(GRID_H * GRID_W * 2), [y][x][xy], in [-1,1]. */
    private fun predictGrid(interp: Interpreter, src: Bitmap): FloatArray? {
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
        val flat = FloatArray(GRID_H * GRID_W * 2)
        for (y in 0 until GRID_H) for (x in 0 until GRID_W) {
            val i = (y * GRID_W + x) * 2
            flat[i] = output[0][y][x][0]
            flat[i + 1] = output[0][y][x][1]
        }
        return if (isSane(flat)) flat else null
    }

    // Sanity: a real page grid spans most of the frame and stays in
    // range; degenerate output keeps the original page untouched.
    private fun isSane(grid: FloatArray): Boolean {
        var minX = 1f; var maxX = -1f; var minY = 1f; var maxY = -1f
        var i = 0
        while (i < grid.size) {
            val gx = grid[i]; val gy = grid[i + 1]
            if (gx.isNaN() || gy.isNaN() || gx.isInfinite() || gy.isInfinite()) return false
            minX = min(minX, gx); maxX = max(maxX, gx)
            minY = min(minY, gy); maxY = max(maxY, gy)
            i += 2
        }
        if (maxX - minX < 0.5f || maxY - minY < 0.5f) return false
        if (minX < -1.2f || maxX > 1.2f || minY < -1.2f || maxY > 1.2f) return false
        return true
    }

    /**
     * One axis-alignment preprocessing pass (AADD paper Sec. 3.3),
     * mirroring the official preprocessor: minimum-area bounding box
     * of the grid boundary -> rotate page axis-aligned -> crop with
     * margin -> re-predict -> map grid back. Returns null when the
     * page is already near axis-aligned or anything looks off.
     */
    private fun apRefine(interp: Interpreter, src: Bitmap, grid: FloatArray): FloatArray? {
        if (src.width.toLong() * src.height > 6_000_000L) return null
        val w = src.width
        val h = src.height
        // Boundary points of the grid, in source pixels.
        val pts = ArrayList<DoubleArray>()
        fun addPoint(gx: Int, gy: Int) {
            val i = (gy * GRID_W + gx) * 2
            pts.add(
                doubleArrayOf(
                    (grid[i] + 1.0) / 2.0 * (w - 1),
                    (grid[i + 1] + 1.0) / 2.0 * (h - 1)
                )
            )
        }
        for (x in 0 until GRID_W) { addPoint(x, 0); addPoint(x, GRID_H - 1) }
        for (y in 0 until GRID_H) { addPoint(0, y); addPoint(GRID_W - 1, y) }

        val hull = convexHull(pts)
        if (hull.size < 3) return null
        val angleDeg = minAreaRectAngleDeg(hull) ?: return null
        if (abs(angleDeg) < AP_MIN_ANGLE_DEG) return null

        // Rotation matrix M (same convention as cv2.getRotationMatrix2D
        // in the official code), expanded to the rotated canvas.
        var cx = 0.0; var cy = 0.0
        for (p in hull) { cx += p[0]; cy += p[1] }
        cx /= hull.size; cy /= hull.size
        val rad = Math.toRadians(angleDeg)
        val alpha = cos(rad); val beta = sin(rad)
        val newW = (h * abs(beta) + w * abs(alpha)).toInt()
        val newH = (h * abs(alpha) + w * abs(beta)).toInt()
        if (newW < 8 || newH < 8) return null
        // M = [alpha, beta, tx; -beta, alpha, ty]
        var tx = (1 - alpha) * cx - beta * cy
        var ty = beta * cx + (1 - alpha) * cy
        tx += newW / 2.0 - cx
        ty += newH / 2.0 - cy

        // Crop box around transformed boundary points, with margin.
        var xMin = Double.MAX_VALUE; var yMin = Double.MAX_VALUE
        var xMax = -Double.MAX_VALUE; var yMax = -Double.MAX_VALUE
        for (p in pts) {
            val rx = alpha * p[0] + beta * p[1] + tx
            val ry = -beta * p[0] + alpha * p[1] + ty
            xMin = min(xMin, rx); xMax = max(xMax, rx)
            yMin = min(yMin, ry); yMax = max(yMax, ry)
        }
        val xMargin = (xMax - xMin) * AP_MARGIN
        val yMargin = (yMax - yMin) * AP_MARGIN
        val cropX0 = max(0, floor(xMin - xMargin).toInt())
        val cropY0 = max(0, floor(yMin - yMargin).toInt())
        val cropX1 = min(newW, floor(xMax + xMargin).toInt() + 1)
        val cropY1 = min(newH, floor(yMax + yMargin).toInt() + 1)
        val cropW = cropX1 - cropX0
        val cropH = cropY1 - cropY0
        if (cropW < 8 || cropH < 8) return null

        // Build the rotated+cropped bitmap by inverse mapping (M is a
        // pure rotation+translation, so M^-1 = [alpha,-beta;beta,alpha]
        // with translation folded in below).
        val srcPx = IntArray(w * h)
        src.getPixels(srcPx, 0, w, 0, 0, w, h)
        val cropPx = IntArray(cropW * cropH)
        for (y in 0 until cropH) {
            val ry = (y + cropY0).toDouble()
            for (x in 0 until cropW) {
                val rx = (x + cropX0).toDouble()
                val dx = rx - tx; val dy = ry - ty
                val sx = alpha * dx - beta * dy
                val sy = beta * dx + alpha * dy
                cropPx[y * cropW + x] = sampleBilinear(srcPx, w, h, sx, sy)
            }
        }
        val crop = Bitmap.createBitmap(cropW, cropH, Bitmap.Config.ARGB_8888)
        crop.setPixels(cropPx, 0, cropW, 0, 0, cropW, cropH)
        val grid2 = try {
            predictGrid(interp, crop)
        } finally {
            crop.recycle()
        } ?: return null

        // Map the refined grid back to original normalized coordinates.
        val out = FloatArray(grid2.size)
        var i = 0
        while (i < grid2.size) {
            val px = (grid2[i] + 1.0) / 2.0 * cropW + cropX0
            val py = (grid2[i + 1] + 1.0) / 2.0 * cropH + cropY0
            val dx = px - tx; val dy = py - ty
            val ox = alpha * dx - beta * dy
            val oy = beta * dx + alpha * dy
            out[i] = (2.0 * ox / w - 1.0).toFloat()
            out[i + 1] = (2.0 * oy / h - 1.0).toFloat()
            i += 2
        }
        return out
    }

    /** Andrew's monotone chain; points as [x, y]. */
    private fun convexHull(points: List<DoubleArray>): List<DoubleArray> {
        val sorted = points.distinctBy { it[0] to it[1] }
            .sortedWith(compareBy({ it[0] }, { it[1] }))
        if (sorted.size < 3) return sorted
        fun cross(o: DoubleArray, a: DoubleArray, b: DoubleArray): Double =
            (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val lower = ArrayList<DoubleArray>()
        for (p in sorted) {
            while (lower.size >= 2 &&
                cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0
            ) lower.removeAt(lower.size - 1)
            lower.add(p)
        }
        val upper = ArrayList<DoubleArray>()
        for (p in sorted.asReversed()) {
            while (upper.size >= 2 &&
                cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0
            ) upper.removeAt(upper.size - 1)
            upper.add(p)
        }
        lower.removeAt(lower.size - 1)
        upper.removeAt(upper.size - 1)
        return lower + upper
    }

    /**
     * Angle (degrees, normalized to (-45, 45]) of the minimum-area
     * bounding rectangle of the hull, in the cv2.minAreaRect +
     * getRotationMatrix2D convention used by the official AP code.
     */
    private fun minAreaRectAngleDeg(hull: List<DoubleArray>): Double? {
        var bestArea = Double.MAX_VALUE
        var bestDeg: Double? = null
        for (i in hull.indices) {
            val a = hull[i]
            val b = hull[(i + 1) % hull.size]
            val phi = atan2(b[1] - a[1], b[0] - a[0])
            val c = cos(-phi); val s = sin(-phi)
            var minX = Double.MAX_VALUE; var maxX = -Double.MAX_VALUE
            var minY = Double.MAX_VALUE; var maxY = -Double.MAX_VALUE
            for (p in hull) {
                val rx = c * p[0] - s * p[1]
                val ry = s * p[0] + c * p[1]
                minX = min(minX, rx); maxX = max(maxX, rx)
                minY = min(minY, ry); maxY = max(maxY, ry)
            }
            val area = (maxX - minX) * (maxY - minY)
            if (area < bestArea) {
                bestArea = area
                var deg = Math.toDegrees(phi)
                while (deg > 45) deg -= 90
                while (deg <= -45) deg += 90
                bestDeg = deg
            }
        }
        return bestDeg
    }

    private fun sampleBilinear(px: IntArray, w: Int, h: Int, sx: Double, sy: Double): Int {
        val cx = sx.coerceIn(0.0, (w - 1).toDouble())
        val cy = sy.coerceIn(0.0, (h - 1).toDouble())
        val x0 = floor(cx).toInt(); val y0 = floor(cy).toInt()
        val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
        val fx = cx - x0; val fy = cy - y0
        val c00 = px[y0 * w + x0]; val c10 = px[y0 * w + x1]
        val c01 = px[y1 * w + x0]; val c11 = px[y1 * w + x1]
        fun chan(shift: Int): Int {
            val v = ((c00 shr shift) and 0xFF) * (1 - fy) * (1 - fx) +
                ((c10 shr shift) and 0xFF) * (1 - fy) * fx +
                ((c01 shr shift) and 0xFF) * fy * (1 - fx) +
                ((c11 shr shift) and 0xFF) * fy * fx
            return v.toInt().coerceIn(0, 255)
        }
        return Color.rgb(chan(16), chan(8), chan(0))
    }

    /**
     * Strip-wise remap (v4.9.2): the old whole-image version allocated
     * two full-resolution IntArrays plus two bitmaps (~120 MB on a
     * 3200px page) and OOM-failed on the phone, which surfaced as
     * "model unavailable". Processing 96-row strips keeps peak extra
     * memory to a few MB at any page size.
     */
    private fun remap(src: Bitmap, grid: FloatArray): Bitmap {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        fun gridAt(x: Int, y: Int, c: Int): Float {
            val gyPos = if (h > 1) y.toFloat() / (h - 1) * (GRID_H - 1) else 0f
            val gy0 = floor(gyPos).toInt().coerceIn(0, GRID_H - 1)
            val gy1 = min(gy0 + 1, GRID_H - 1)
            val wy = gyPos - gy0
            val gxPos = if (w > 1) x.toFloat() / (w - 1) * (GRID_W - 1) else 0f
            val gx0 = floor(gxPos).toInt().coerceIn(0, GRID_W - 1)
            val gx1 = min(gx0 + 1, GRID_W - 1)
            val wx = gxPos - gx0
            fun g(gx: Int, gy: Int): Float = grid[(gy * GRID_W + gx) * 2 + c]
            return g(gx0, gy0) * (1 - wy) * (1 - wx) + g(gx1, gy0) * (1 - wy) * wx +
                g(gx0, gy1) * wy * (1 - wx) + g(gx1, gy1) * wy * wx
        }
        val stripH = 96
        var y0 = 0
        while (y0 < h) {
            val rows = min(stripH, h - y0)
            // Source rows this strip can sample (grid y extremes).
            var minSy = h - 1; var maxSy = 0
            for (y in y0 until y0 + rows step 8) {
                for (x in 0 until w step 32) {
                    val sy = ((gridAt(x, y, 1) + 1f) / 2f * (h - 1)).toInt()
                    if (sy < minSy) minSy = sy
                    if (sy > maxSy) maxSy = sy
                }
            }
            minSy = max(0, minSy - 2); maxSy = min(h - 1, maxSy + 2)
            val srcRows = maxSy - minSy + 1
            val srcPx = IntArray(w * srcRows)
            src.getPixels(srcPx, 0, w, 0, minSy, w, srcRows)
            val outPx = IntArray(w * rows)
            for (y in 0 until rows) {
                for (x in 0 until w) {
                    val sx = ((gridAt(x, y0 + y, 0) + 1f) / 2f * (w - 1)).toDouble()
                    val sy = ((gridAt(x, y0 + y, 1) + 1f) / 2f * (h - 1)).toDouble()
                    outPx[y * w + x] = sampleBilinear(
                        srcPx, w, srcRows, sx, sy - minSy)
                }
            }
            out.setPixels(outPx, 0, w, 0, y0, w, rows)
            y0 += rows
        }
        return out
    }

}
