package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.util.Log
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
 * applied to the page here so text detail is kept.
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
 * v4.10 reliability rework (diagnosed from the v4.9.2 code):
 * - Work bitmap is capped exactly at 2600px / 6MP before anything
 *   allocates (the old loadBitmap cap silently decoded up to ~2x).
 * - Plain CPU inference runs FIRST. NNAPI used to run first and a
 *   silently-wrong (insane) grid never retried on CPU; now an insane
 *   grid or an inference throw retries the other delegate once.
 * - No permanent "failed" latch: a transient OOM/load failure no
 *   longer disables dewarp for the rest of the process.
 * - Inference, AP refine and remap are separate stages; a remap OOM
 *   retries at half resolution with the SAME grid instead of
 *   discarding the model result. Failures carry a stage code.
 * - Landscape pages are rotated to portrait for the model (it is
 *   trained on portrait pages) and rotated back afterwards.
 * - Strip remap source-row bounds are sampled densely from the grid
 *   and clamped to [0, h-1] with srcRows >= 1 guaranteed.
 *
 * Lazy load on first dewarp use only — never at app launch. Throws
 * [DewarpException] with a stage code; callers keep the original
 * page and surface the reason. Never returns null.
 */
object AiDewarp {

    private const val TAG = "AiDewarp"
    private const val ASSET_AADD = "aadd_grid_int8.tflite"
    private const val ASSET_UVDOC = "uvdoc_grid_int8.tflite"
    private const val IN_W = 488
    private const val IN_H = 712
    private const val GRID_W = 31
    private const val GRID_H = 45
    private const val AP_MARGIN = 0.03
    private const val AP_MIN_ANGLE_DEG = 1.5

    /** Exact work caps: long side and total pixels. */
    const val MAX_WORK_DIM = 2600
    const val MAX_WORK_PIXELS = 6_000_000L

    class DewarpException(val stage: String, message: String, cause: Throwable? = null) :
        Exception("[$stage] $message", cause)

    private var appContext: Context? = null

    private class ModelState(val name: String) {
        var interpreter: Interpreter? = null
        var interpreterIsNnapi = false
        // Set when NNAPI produced garbage/threw: skip it next time.
        // Never a permanent disable of the model itself.
        var nnapiBad = false
    }

    private val aaddState = ModelState("AADD")
    private val uvdocState = ModelState("UVDoc")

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
            val options = Interpreter.Options().apply { setNumThreads(4) }
            if (useNnapi) options.setUseNNAPI(true)
            Interpreter(buffer, options)
        } catch (t: Throwable) {
            Log.w(TAG, "load $asset nnapi=$useNnapi failed: ${t.message}")
            null
        }
    }

    @Synchronized
    private fun interpreterFor(
        context: Context, asset: String, state: ModelState, useNnapi: Boolean
    ): Interpreter? {
        state.interpreter?.let {
            if (state.interpreterIsNnapi == useNnapi) return it
            dropInterpreter(state)
        }
        val interp = loadInterpreter(context, asset, useNnapi) ?: return null
        state.interpreter = interp
        state.interpreterIsNnapi = useNnapi
        return interp
    }

    @Synchronized
    private fun dropInterpreter(state: ModelState) {
        try { state.interpreter?.close() } catch (t: Throwable) {}
        state.interpreter = null
    }

    /**
     * Flatten a curved page. Returns a NEW bitmap (long side capped
     * at [MAX_WORK_DIM], same orientation as [src]); the caller owns
     * it and still owns [src]. Throws [DewarpException] on failure.
     */
    @Synchronized
    fun dewarp(context: Context, src: Bitmap): Bitmap {
        val t0 = System.currentTimeMillis()
        // Stage PREPARE: exact cap + landscape -> portrait.
        var work: Bitmap
        var rotated = false
        try {
            // Copy first: capBitmap may recycle its input when scaling,
            // and the caller still owns [src].
            val copy = src.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw DewarpException("PREPARE", "تعذر نسخ الصفحة")
            work = ScanProcessing.capBitmap(copy, MAX_WORK_DIM, MAX_WORK_PIXELS)
            if (work.width > work.height) {
                val r = rotate(work, 90)
                if (r !== work) work.recycle()
                work = r
                rotated = true
            }
        } catch (t: Throwable) {
            throw DewarpException("PREPARE", "تعذر تجهيز الصفحة لفك الانحناء", t)
        }
        Log.i(TAG, "dewarp start ${src.width}x${src.height} -> work ${work.width}x${work.height} rotated=$rotated")
        try {
            val errors = ArrayList<String>()
            for ((asset, state, useAp) in listOf(
                Triple(ASSET_AADD, aaddState, true),
                Triple(ASSET_UVDOC, uvdocState, false)
            )) {
                try {
                    val out = dewarpWith(context, work, asset, state, useAp)
                    val result = if (rotated) {
                        val back = rotate(out, 270)
                        if (back !== out) out.recycle()
                        back
                    } else out
                    Log.i(TAG, "dewarp ok via ${state.name} in ${System.currentTimeMillis() - t0}ms")
                    return result
                } catch (e: DewarpException) {
                    errors.add("${state.name}:${e.stage}")
                    Log.w(TAG, "dewarp ${state.name} failed stage=${e.stage}: ${e.message}")
                } catch (t: Throwable) {
                    errors.add("${state.name}:UNKNOWN")
                    Log.w(TAG, "dewarp ${state.name} failed: ${t.message}", t)
                }
            }
            throw DewarpException(
                "MODEL",
                "تعذر فك الانحناء (${errors.joinToString("، ")}) — الصفحة الأصلية كما هي"
            )
        } finally {
            work.recycle()
        }
    }

    private fun rotate(src: Bitmap, degrees: Int): Bitmap {
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    private fun dewarpWith(
        context: Context,
        work: Bitmap,
        asset: String,
        state: ModelState,
        useAp: Boolean
    ): Bitmap {
        // Stage INFERENCE (+GRID sanity), CPU first, NNAPI retry.
        val delegates = if (state.nnapiBad) listOf(false) else listOf(false, true)
        var grid: FloatArray? = null
        var lastError: DewarpException? = null
        for (nnapi in delegates) {
            val interp = interpreterFor(context, asset, state, nnapi)
            if (interp == null) {
                lastError = DewarpException("LOAD", "تعذر تحميل نموذج ${state.name}")
                continue
            }
            try {
                val g = predictGrid(interp, work)
                if (g != null) { grid = g; break }
                // Insane grid: the delegate silently computed garbage.
                // This used to be final; now retry the other delegate.
                Log.w(TAG, "${state.name} insane grid nnapi=$nnapi, retrying other delegate")
                if (nnapi) state.nnapiBad = true
                dropInterpreter(state)
                lastError = DewarpException("GRID", "شبكة ${state.name} غير سليمة على هذا الجهاز")
            } catch (t: Throwable) {
                Log.w(TAG, "${state.name} inference threw nnapi=$nnapi: ${t.message}")
                if (nnapi) state.nnapiBad = true
                dropInterpreter(state)
                lastError = DewarpException("INFERENCE", "فشل استدلال ${state.name}", t)
            }
        }
        val firstGrid = grid ?: throw (lastError
            ?: DewarpException("LOAD", "تعذر تحميل نموذج ${state.name}"))

        // Stage AP (optional refine; any failure keeps first grid).
        var finalGrid = firstGrid
        if (useAp) {
            try {
                val interp = state.interpreter
                if (interp != null) {
                    apRefine(interp, work, firstGrid)?.let { refined ->
                        if (isSane(refined)) finalGrid = refined
                        else Log.w(TAG, "AP refined grid insane, keeping first grid")
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AP refine failed, keeping first grid: ${t.message}")
            }
        }

        // Stage REMAP, separate from inference: OOM retries at half
        // resolution with the same grid instead of losing the result.
        return try {
            remap(work, finalGrid)
        } catch (oom: OutOfMemoryError) {
            Log.w(TAG, "remap OOM at ${work.width}x${work.height}, retrying half resolution")
            val half = Bitmap.createScaledBitmap(
                work, max(1, work.width / 2), max(1, work.height / 2), true
            )
            try {
                remap(half, finalGrid)
            } catch (t: Throwable) {
                throw DewarpException("REMAP", "نفدت الذاكرة أثناء إعادة رسم الصفحة", t)
            } finally {
                half.recycle()
            }
        } catch (t: Throwable) {
            throw DewarpException("REMAP", "فشلت إعادة رسم الصفحة", t)
        }
    }

    /** Grid as FloatArray(GRID_H * GRID_W * 2), [y][x][xy], in [-1,1]; null when insane. */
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

    /**
     * Sanity with a fold check (v4.10, carefully relaxed): a real page
     * grid spans a good part of the frame, stays near [-1,1], moves
     * right/down on average, and almost never folds (negative signed
     * cell area). Degenerate output keeps the original page.
     */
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
        if (maxX - minX < 0.35f || maxY - minY < 0.35f) return false
        if (minX < -1.35f || maxX > 1.35f || minY < -1.35f || maxY > 1.35f) return false
        fun gx(x: Int, y: Int) = grid[(y * GRID_W + x) * 2]
        fun gy(x: Int, y: Int) = grid[(y * GRID_W + x) * 2 + 1]
        // Mean direction must be rightwards and downwards.
        var sumDx = 0.0; var sumDy = 0.0
        for (y in 0 until GRID_H) sumDx += gx(GRID_W - 1, y) - gx(0, y)
        for (x in 0 until GRID_W) sumDy += gy(x, GRID_H - 1) - gy(x, 0)
        if (sumDx <= 0 || sumDy <= 0) return false
        // Fold check: signed area of each grid cell (TL,TR,BR,BL).
        var folded = 0
        var cells = 0
        for (y in 0 until GRID_H - 1) for (x in 0 until GRID_W - 1) {
            val ax = gx(x, y); val ay = gy(x, y)
            val bx = gx(x + 1, y); val by = gy(x + 1, y)
            val cx = gx(x + 1, y + 1); val cy = gy(x + 1, y + 1)
            val dx = gx(x, y + 1); val dy = gy(x, y + 1)
            val area2 = (ax * by - bx * ay) + (bx * cy - cx * by) +
                (cx * dy - dx * cy) + (dx * ay - ax * dy)
            cells++
            if (area2 <= 0f) folded++
        }
        // A curved book spine can fold a few cells; wholesale folding
        // means garbage. Allow at most 3% folded cells.
        if (folded > max(2, cells * 3 / 100)) return false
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
        if (cropW.toLong() * cropH > MAX_WORK_PIXELS) return null

        // Build the rotated+cropped bitmap by inverse mapping (M is a
        // pure rotation+translation, so M^-1 = [alpha,-beta;beta,alpha]
        // with translation folded in below). Strip-wise source reads
        // keep peak memory bounded on a 6MP work page.
        val cropPx = IntArray(cropW * cropH)
        // Read the whole work page once (<=6MP = <=24MB): the exact
        // work cap makes this bounded now.
        val srcPx = IntArray(w * h)
        src.getPixels(srcPx, 0, w, 0, 0, w, h)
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
        val cx = sx.coerceIn(0.0, max(0, w - 1).toDouble())
        val cy = sy.coerceIn(0.0, max(0, h - 1).toDouble())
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
     * Strip-wise remap: processing 96-row strips keeps peak extra
     * memory to a few MB at any page size. Source-row bounds for a
     * strip are sampled densely from the grid (every row, x step 4),
     * padded, then clamped to [0, h-1] with srcRows >= 1 (v4.10 —
     * the old step-8/step-32 sampling could miss grid extremes and
     * clamp-sample wrong rows at strip edges).
     */
    private fun remap(src: Bitmap, grid: FloatArray): Bitmap {
        val w = src.width
        val h = src.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Precompute per-output-row grid row interpolation.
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
            // Exact-enough source rows this strip can sample.
            var minSy = Double.MAX_VALUE; var maxSy = -Double.MAX_VALUE
            var y = y0
            while (y < y0 + rows) {
                var x = 0
                while (x < w) {
                    val sy = (gridAt(x, y, 1) + 1.0) / 2.0 * (h - 1)
                    if (sy < minSy) minSy = sy
                    if (sy > maxSy) maxSy = sy
                    x += 4
                }
                // Always include the last column.
                val syEnd = (gridAt(w - 1, y, 1) + 1.0) / 2.0 * (h - 1)
                if (syEnd < minSy) minSy = syEnd
                if (syEnd > maxSy) maxSy = syEnd
                y++
            }
            val pad = 4
            val srcY0 = floor(minSy).toInt().coerceIn(0, h - 1)
            val srcY1 = floor(maxSy).toInt().coerceIn(0, h - 1)
            val minRow = max(0, min(srcY0, srcY1) - pad)
            val maxRow = min(h - 1, max(srcY0, srcY1) + pad)
            val srcRows = max(1, maxRow - minRow + 1)
            val srcPx = IntArray(w * srcRows)
            src.getPixels(srcPx, 0, w, 0, minRow, w, srcRows)
            val outPx = IntArray(w * rows)
            for (ry in 0 until rows) {
                val oy = y0 + ry
                for (x in 0 until w) {
                    val sx = ((gridAt(x, oy, 0) + 1f) / 2f * (w - 1)).toDouble()
                    val sy = ((gridAt(x, oy, 1) + 1f) / 2f * (h - 1)).toDouble()
                    outPx[ry * w + x] = sampleBilinear(srcPx, w, srcRows, sx, sy - minRow)
                }
            }
            out.setPixels(outPx, 0, w, 0, y0, w, rows)
            y0 += rows
        }
        return out
    }
}
