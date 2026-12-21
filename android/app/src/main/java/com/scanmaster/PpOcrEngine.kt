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
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Offline PP-OCR (PaddlePaddle/PaddleOCR, Apache-2.0) text extraction:
 * PP-OCRv6_tiny_det line detection + PP-OCRv6_tiny_rec recognition for
 * English/Latin/digits (v6 has no Arabic in its dictionary), and
 * arabic_PP-OCRv5_mobile_rec for Arabic — still the newest official
 * Arabic recognizer. PP-OCRv5_mobile_det / en_PP-OCRv5_mobile_rec stay
 * bundled as automatic fallbacks if a v6 model fails to load or run.
 * Converted ONNX → TFLite with dynamic-range (int8 weight) quantization.
 * Inference is fully on-device; no network at runtime.
 *
 * Models load lazily on first OCR use — never at app launch — and every
 * failure path returns null so the caller falls back to Tesseract/ML Kit.
 * Throwable, not Exception: native load failures surface as
 * UnsatisfiedLinkError (an Error), which crashed v4.4.0 at startup.
 *
 * Arabic note: the Arabic CTC recognizer scans left-to-right, so it emits
 * Arabic in visual order; we reverse grapheme order back to logical RTL
 * and merge digit/Latin tokens recovered by the English recognizer at
 * their CTC x-positions (the Arabic model tends to drop embedded digits).
 * Reading order uses a geometric XY-cut over detected lines.
 */
object PpOcrEngine {

    private const val DET_SIZE = 960
    private const val REC_H = 48
    private const val REC_W = 1024

    private var appContext: Context? = null
    private val interpreters = HashMap<String, Interpreter?>()
    private val failed = HashSet<String>()
    private val dicts = HashMap<String, List<String>>()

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
        // XNNPACK (default) first, plain CPU retry: a delegate op failure
        // must never take OCR — or the app — down.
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

    private fun dict(asset: String): List<String>? {
        dicts[asset]?.let { return it }
        val ctx = appContext ?: return null
        return try {
            val lines = ctx.assets.open(asset).bufferedReader(Charsets.UTF_8).readLines()
            dicts[asset] = lines
            lines
        } catch (t: Throwable) {
            null
        }
    }

    /** One OCR word with confidence and normalized page box (0..1). */
    data class OcrWord(
        val text: String,
        val confidence: Float,
        val x: Float, val y: Float, val w: Float, val h: Float
    )

    /** One OCR line in reading order with its words. */
    data class OcrLine(val text: String, val confidence: Float, val words: List<OcrWord>)

    // Word span inside a line crop: x fractions of the crop width.
    private class WordSpan(val text: String, val x0: Float, val x1: Float)

    private class Line(
        val quad: FloatArray, // TL,TR,BR,BL in page pixels
        val text: String,
        val arabic: Boolean,
        val confidence: Float = 0f,
        val wordSpans: List<WordSpan> = emptyList()
    ) {
        val left get() = min(quad[0], quad[6])
        val right get() = max(quad[2], quad[4])
        val top get() = min(quad[1], quad[3])
        val bottom get() = max(quad[5], quad[7])
        val height get() = max(1f, bottom - top)
        val centerY get() = (top + bottom) / 2f
    }

    /**
     * Extract text from a page bitmap. [lang] is "ara", "eng" or "ara+eng".
     * Returns null on any failure or empty result (caller falls back).
     */
    @Synchronized
    private fun extractLines(bitmap: Bitmap, lang: String): List<Line>? {
        val boxes = detectLines(bitmap) ?: return null
        if (boxes.isEmpty()) return null
        val lines = ArrayList<Line>()
        for (quad in boxes) {
            val crop = warpCrop(bitmap, quad) ?: continue
            val line = recognizeLine(crop, quad, lang)
            if (crop !== bitmap) crop.recycle()
            if (line != null && line.text.isNotBlank()) lines.add(line)
        }
        if (lines.isEmpty()) return null
        return readingOrder(lines)
    }

    /**
     * Structured OCR: lines in reading order, each with word boxes
     * (normalized 0..1, origin top-left) and confidence. Used for the
     * searchable-PDF text layer and the word-by-word correction screen.
     * Returns null on any failure (caller falls back).
     */
    @Synchronized
    fun ocrStructured(bitmap: Bitmap, lang: String): List<OcrLine>? {
        return try {
            val ordered = extractLines(bitmap, lang) ?: return null
            val pw = max(1, bitmap.width).toFloat()
            val ph = max(1, bitmap.height).toFloat()
            ordered.map { line ->
                val words = if (line.wordSpans.isNotEmpty()) {
                    line.wordSpans.map { span ->
                        val wx = line.left + span.x0 * (line.right - line.left)
                        val ww = max(0.004f, (span.x1 - span.x0)) * (line.right - line.left)
                        OcrWord(
                            span.text, line.confidence,
                            (wx / pw).coerceIn(0f, 1f),
                            (line.top / ph).coerceIn(0f, 1f),
                            (ww / pw).coerceIn(0.004f, 1f),
                            ((line.bottom - line.top) / ph).coerceIn(0.004f, 1f)
                        )
                    }
                } else {
                    // No spans recovered: distribute words across the line box.
                    val parts = line.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
                    val rtl = line.arabic
                    parts.mapIndexed { i, part ->
                        val frac = if (parts.isEmpty()) 0f else i.toFloat() / parts.size
                        val xFrac = if (rtl) 1f - frac - 1f / max(1, parts.size) else frac
                        OcrWord(
                            part, line.confidence,
                            ((line.left + xFrac * (line.right - line.left)) / pw).coerceIn(0f, 1f),
                            (line.top / ph).coerceIn(0f, 1f),
                            (((line.right - line.left) / max(1, parts.size)) / pw).coerceIn(0.004f, 1f),
                            ((line.bottom - line.top) / ph).coerceIn(0.004f, 1f)
                        )
                    }
                }
                OcrLine(line.text.trim(), line.confidence, words)
            }
        } catch (t: Throwable) {
            null
        }
    }

    @Synchronized
    fun ocr(bitmap: Bitmap, lang: String): String? {
        return try {
            val ordered = extractLines(bitmap, lang) ?: return null
            val sb = StringBuilder()
            var prev: Line? = null
            for (line in ordered) {
                val p = prev
                if (p != null) {
                    val gap = line.top - p.bottom
                    sb.append(if (gap > 1.6f * max(p.height, line.height)) "\n\n" else "\n")
                }
                sb.append(line.text.trim())
                prev = line
            }
            sb.toString().trim().ifEmpty { null }
        } catch (t: Throwable) {
            null
        }
    }

    // ---------- detection (DBNet probability map) ----------

    private fun detectLines(bitmap: Bitmap): List<FloatArray>? {
        // PP-OCRv6 tiny first (official DB params thresh 0.2 / box 0.45 /
        // unclip 1.4); PP-OCRv5 mobile fallback (0.3 / 0.55 / 1.5).
        detectWith("ppocr6_det_tiny.tflite", bitmap, 0.2f, 0.45, 1.4f)?.let {
            if (it.isNotEmpty()) return it
        }
        return detectWith("ppocr_det.tflite", bitmap, 0.3f, 0.55, 1.5f)
    }

    private fun detectWith(
        asset: String, bitmap: Bitmap,
        thresh: Float, boxScore: Double, unclipRatio: Float
    ): List<FloatArray>? {
        val interp = interpreter(asset) ?: return null
        return try {
            runDetect(interp, bitmap, thresh, boxScore, unclipRatio)
        } catch (t: Throwable) {
            dropInterpreter(asset)
            val retry = interpreter(asset) ?: return null
            try { runDetect(retry, bitmap, thresh, boxScore, unclipRatio) } catch (t2: Throwable) {
                failed.add(asset)
                null
            }
        }
    }

    private fun runDetect(
        interp: Interpreter, bitmap: Bitmap,
        thresh: Float, boxScore: Double, unclipRatio: Float
    ): List<FloatArray> {
        val w0 = bitmap.width
        val h0 = bitmap.height
        val scale = DET_SIZE.toFloat() / max(w0, h0)
        val nw = max(1, Math.round(w0 * scale))
        val nh = max(1, Math.round(h0 * scale))
        val canvasBmp = Bitmap.createBitmap(DET_SIZE, DET_SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, null, android.graphics.Rect(0, 0, nw, nh), Paint(Paint.FILTER_BITMAP_FLAG))
        val px = IntArray(DET_SIZE * DET_SIZE)
        canvasBmp.getPixels(px, 0, DET_SIZE, 0, 0, DET_SIZE, DET_SIZE)
        canvasBmp.recycle()

        // Official preprocessing: BGR, (x/255 - mean) / std, ImageNet stats.
        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val input = ByteBuffer.allocateDirect(DET_SIZE * DET_SIZE * 3 * 4)
            .order(ByteOrder.nativeOrder())
        for (c in px) {
            input.putFloat(((c and 0xFF) / 255f - mean[0]) / std[0])          // B
            input.putFloat((((c shr 8) and 0xFF) / 255f - mean[1]) / std[1]) // G
            input.putFloat((((c shr 16) and 0xFF) / 255f - mean[2]) / std[2]) // R
        }
        input.rewind()
        val output = ByteBuffer.allocateDirect(DET_SIZE * DET_SIZE * 4)
            .order(ByteOrder.nativeOrder())
        interp.run(input, output)
        output.rewind()
        val prob = FloatArray(DET_SIZE * DET_SIZE)
        output.asFloatBuffer().get(prob)

        // Connected components over prob > thresh (DB thresh).
        val mask = BooleanArray(DET_SIZE * DET_SIZE)
        for (i in prob.indices) mask[i] = prob[i] > thresh
        val label = IntArray(DET_SIZE * DET_SIZE) { -1 }
        val boxes = ArrayList<FloatArray>()
        val stack = IntArray(DET_SIZE * DET_SIZE)
        for (start in mask.indices) {
            if (!mask[start] || label[start] >= 0) continue
            var sp = 0
            stack[sp++] = start
            label[start] = start
            val points = ArrayList<Int>()
            var probSum = 0.0
            while (sp > 0) {
                val i = stack[--sp]
                points.add(i)
                probSum += prob[i]
                val x = i % DET_SIZE
                val y = i / DET_SIZE
                if (x > 0 && mask[i - 1] && label[i - 1] < 0) { label[i - 1] = start; stack[sp++] = i - 1 }
                if (x < DET_SIZE - 1 && mask[i + 1] && label[i + 1] < 0) { label[i + 1] = start; stack[sp++] = i + 1 }
                if (y > 0 && mask[i - DET_SIZE] && label[i - DET_SIZE] < 0) { label[i - DET_SIZE] = start; stack[sp++] = i - DET_SIZE }
                if (y < DET_SIZE - 1 && mask[i + DET_SIZE] && label[i + DET_SIZE] < 0) { label[i + DET_SIZE] = start; stack[sp++] = i + DET_SIZE }
            }
            if (points.size < 20) continue
            val score = probSum / points.size
            if (score < boxScore) continue
            val pts = FloatArray(points.size * 2)
            for ((idx, i) in points.withIndex()) {
                pts[idx * 2] = (i % DET_SIZE).toFloat()
                pts[idx * 2 + 1] = (i / DET_SIZE).toFloat()
            }
            val rect = minAreaRect(pts) ?: continue
            val expanded = unclip(rect, unclipRatio)
            val ordered = orderQuad(expanded)
            val w = hypot(ordered[2] - ordered[0], ordered[3] - ordered[1])
            val h = hypot(ordered[6] - ordered[0], ordered[7] - ordered[1])
            if (w < 12f || h < 6f) continue
            // Back to page pixels.
            for (i in ordered.indices) ordered[i] /= scale
            boxes.add(ordered)
        }
        return boxes
    }

    /** Convex hull (Andrew) + rotating calipers minimum-area rectangle. */
    private fun minAreaRect(pts: FloatArray): FloatArray? {
        val n = pts.size / 2
        if (n < 4) return null
        val idx = (0 until n).sortedWith(compareBy({ pts[it * 2] }, { pts[it * 2 + 1] }))
        fun cross(o: Int, a: Int, b: Int): Float {
            return (pts[a * 2] - pts[o * 2]) * (pts[b * 2 + 1] - pts[o * 2 + 1]) -
                (pts[a * 2 + 1] - pts[o * 2 + 1]) * (pts[b * 2] - pts[o * 2])
        }
        val hull = ArrayList<Int>()
        for (i in idx) {
            while (hull.size >= 2 && cross(hull[hull.size - 2], hull[hull.size - 1], i) <= 0f) {
                hull.removeAt(hull.size - 1)
            }
            hull.add(i)
        }
        val lower = hull.size
        for (k in idx.size - 2 downTo 0) {
            val i = idx[k]
            while (hull.size > lower && cross(hull[hull.size - 2], hull[hull.size - 1], i) <= 0f) {
                hull.removeAt(hull.size - 1)
            }
            hull.add(i)
        }
        if (hull.size > 1) hull.removeAt(hull.size - 1)
        if (hull.size < 3) return null
        var bestArea = Float.MAX_VALUE
        var best: FloatArray? = null
        for (e in hull.indices) {
            val a = hull[e]
            val b = hull[(e + 1) % hull.size]
            val ex = pts[b * 2] - pts[a * 2]
            val ey = pts[b * 2 + 1] - pts[a * 2 + 1]
            val len = hypot(ex, ey)
            if (len < 1e-3f) continue
            val ux = ex / len; val uy = ey / len
            val vx = -uy; val vy = ux
            var minU = Float.MAX_VALUE; var maxU = -Float.MAX_VALUE
            var minV = Float.MAX_VALUE; var maxV = -Float.MAX_VALUE
            for (i in hull) {
                val u = pts[i * 2] * ux + pts[i * 2 + 1] * uy
                val v = pts[i * 2] * vx + pts[i * 2 + 1] * vy
                if (u < minU) minU = u; if (u > maxU) maxU = u
                if (v < minV) minV = v; if (v > maxV) maxV = v
            }
            val area = (maxU - minU) * (maxV - minV)
            if (area < bestArea) {
                bestArea = area
                best = floatArrayOf(
                    minU * ux + minV * vx, minU * uy + minV * vy,
                    maxU * ux + minV * vx, maxU * uy + minV * vy,
                    maxU * ux + maxV * vx, maxU * uy + maxV * vy,
                    minU * ux + maxV * vx, minU * uy + maxV * vy
                )
            }
        }
        return best
    }

    /** DB unclip: offset each edge outward by area*ratio/perimeter. */
    private fun unclip(quad: FloatArray, ratio: Float): FloatArray {
        var area = 0f
        var per = 0f
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            area += quad[i * 2] * quad[j * 2 + 1] - quad[j * 2] * quad[i * 2 + 1]
            per += hypot(quad[j * 2] - quad[i * 2], quad[j * 2 + 1] - quad[i * 2 + 1])
        }
        area = abs(area) / 2f
        if (per < 1e-3f) return quad
        val dist = area * ratio / per
        // Offset lines: for edge i, normal pointing outward (away from centroid).
        var cx = 0f; var cy = 0f
        for (i in 0 until 4) { cx += quad[i * 2]; cy += quad[i * 2 + 1] }
        cx /= 4f; cy /= 4f
        val lines = Array(4) { FloatArray(3) } // a,b,c with a*x+b*y=c
        for (i in 0 until 4) {
            val j = (i + 1) % 4
            val ex = quad[j * 2] - quad[i * 2]
            val ey = quad[j * 2 + 1] - quad[i * 2 + 1]
            val len = max(1e-3f, hypot(ex, ey))
            var nx = -ey / len
            var ny = ex / len
            val mx = (quad[i * 2] + quad[j * 2]) / 2f - cx
            val my = (quad[i * 2 + 1] + quad[j * 2 + 1]) / 2f - cy
            if (nx * mx + ny * my < 0) { nx = -nx; ny = -ny }
            lines[i][0] = nx; lines[i][1] = ny
            lines[i][2] = nx * quad[i * 2] + ny * quad[i * 2 + 1] + dist
        }
        val out = FloatArray(8)
        for (i in 0 until 4) {
            val prev = lines[(i + 3) % 4]
            val cur = lines[i]
            val det = prev[0] * cur[1] - cur[0] * prev[1]
            if (abs(det) < 1e-6f) {
                out[i * 2] = quad[i * 2]; out[i * 2 + 1] = quad[i * 2 + 1]
            } else {
                out[i * 2] = (prev[2] * cur[1] - cur[2] * prev[1]) / det
                out[i * 2 + 1] = (cur[0] * prev[2] - prev[0] * cur[2]) / det
            }
        }
        return out
    }

    private fun orderQuad(q: FloatArray): FloatArray {
        val pts = (0 until 4).map { floatArrayOf(q[it * 2], q[it * 2 + 1]) }
        val byY = pts.sortedBy { it[1] }
        val top = byY.take(2).sortedBy { it[0] }
        val bot = byY.drop(2).sortedBy { it[0] }
        return floatArrayOf(
            top[0][0], top[0][1], top[1][0], top[1][1],
            bot[1][0], bot[1][1], bot[0][0], bot[0][1]
        )
    }

    private fun warpCrop(bitmap: Bitmap, quad: FloatArray): Bitmap? {
        val w = max(
            hypot(quad[2] - quad[0], quad[3] - quad[1]),
            hypot(quad[4] - quad[6], quad[5] - quad[7])
        ).toInt()
        val h = max(
            hypot(quad[6] - quad[0], quad[7] - quad[1]),
            hypot(quad[4] - quad[2], quad[5] - quad[3])
        ).toInt()
        if (w < 8 || h < 8) return null
        // Vertical text line: rotate so recognition sees it horizontally.
        val vertical = h > w * 1.5f
        val outW = if (vertical) h else w
        val outH = if (vertical) w else h
        val dst = if (vertical) {
            floatArrayOf(0f, outH.toFloat(), 0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat())
        } else {
            floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
        }
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(quad, 0, dst, 0, 4)) return null
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    // ---------- recognition (CTC) ----------

    private class RecResult(
        val text: String,
        val confidence: Float,
        val charX: List<Float> // x fraction per emitted character
    )

    private fun recognize(asset: String, dictAsset: String, crop: Bitmap): RecResult? {
        val interp = interpreter(asset) ?: return null
        val charset = dict(dictAsset) ?: return null
        return try {
            runRecognize(interp, charset, crop)
        } catch (t: Throwable) {
            dropInterpreter(asset)
            val retry = interpreter(asset) ?: return null
            try { runRecognize(retry, charset, crop) } catch (t2: Throwable) {
                failed.add(asset)
                null
            }
        }
    }

    private fun runRecognize(interp: Interpreter, charset: List<String>, crop: Bitmap): RecResult {
        val ratio = crop.width.toFloat() / max(1, crop.height)
        val tw = min(REC_W, max(32, ceil(REC_H * ratio).toInt()))
        val scaled = Bitmap.createScaledBitmap(crop, tw, REC_H, true)
        val px = IntArray(tw * REC_H)
        scaled.getPixels(px, 0, tw, 0, 0, tw, REC_H)
        if (scaled !== crop) scaled.recycle()
        val input = ByteBuffer.allocateDirect(REC_H * REC_W * 3 * 4)
            .order(ByteOrder.nativeOrder())
        // BGR, (x/255 - 0.5) / 0.5, right-padded with zeros.
        for (y in 0 until REC_H) {
            for (x in 0 until REC_W) {
                if (x < tw) {
                    val c = px[y * tw + x]
                    input.putFloat(((c and 0xFF) / 255f - 0.5f) / 0.5f)
                    input.putFloat((((c shr 8) and 0xFF) / 255f - 0.5f) / 0.5f)
                    input.putFloat((((c shr 16) and 0xFF) / 255f - 0.5f) / 0.5f)
                } else {
                    input.putFloat(0f); input.putFloat(0f); input.putFloat(0f)
                }
            }
        }
        input.rewind()
        val classes = charset.size + 2 // blank + dict + space
        val output = ByteBuffer.allocateDirect(128 * classes * 4)
            .order(ByteOrder.nativeOrder())
        interp.run(input, output)
        output.rewind()
        val fb = output.asFloatBuffer()
        val sb = StringBuilder()
        val charX = ArrayList<Float>()
        var confSum = 0f
        var prev = -1
        for (t in 0 until 128) {
            var best = 0
            var bestV = -Float.MAX_VALUE
            for (c in 0 until classes) {
                val v = fb.get(t * classes + c)
                if (v > bestV) { bestV = v; best = c }
            }
            if (best != 0 && best != prev) {
                when {
                    best - 1 < charset.size -> sb.append(charset[best - 1])
                    best == charset.size + 1 -> sb.append(' ')
                    else -> { prev = best; continue }
                }
                confSum += bestV
                charX.add(t / 127f)
            }
            prev = best
        }
        val conf = if (charX.isEmpty()) 0f else confSum / charX.size
        return RecResult(sb.toString(), conf, charX)
    }

    /**
     * English/Latin/digit recognition: PP-OCRv6 tiny first, PP-OCRv5
     * English as fallback when v6 fails to load/run or reads nothing.
     */
    private fun recognizeEnglish(crop: Bitmap): RecResult? {
        val v6 = recognize("ppocr6_rec_en_tiny.tflite", "ppocr6_dict_en.txt", crop)
        if (v6 != null && v6.text.isNotBlank()) return v6
        return recognize("ppocr_rec_en.tflite", "ppocr_dict_en.txt", crop) ?: v6
    }

    private fun isArabicChar(c: Char): Boolean =
        c in '\u0600'..'\u06FF' || c in '\u0750'..'\u077F' ||
            c in '\u08A0'..'\u08FF' || c in '\uFB50'..'\uFDFF' || c in '\uFE70'..'\uFEFF'

    /**
     * Arabic recognizer emits visual order; reverse to logical order while
     * keeping embedded digit/Latin runs readable, and merge digit/Latin
     * tokens from the English recognizer at their x-positions.
     */
    private fun arabicLogical(ar: RecResult, en: RecResult?): Pair<String, List<WordSpan>> {
        // Word tokens with x spans from the Arabic pass (visual order).
        val tokens = ArrayList<WordSpan>()
        var word = StringBuilder()
        var wordX = ArrayList<Float>()
        fun flush() {
            if (word.isNotEmpty()) {
                // Reverse graphemes: Arabic letters were emitted reversed.
                val x0 = (wordX.minOrNull() ?: 0f).coerceIn(0f, 1f)
                val x1 = (wordX.maxOrNull() ?: 1f).coerceIn(0f, 1f)
                tokens.add(WordSpan(word.toString().reversed(), min(x0, x1), max(x0, x1)))
                word = StringBuilder(); wordX = ArrayList()
            }
        }
        for ((i, c) in ar.text.withIndex()) {
            if (c == ' ') flush() else { word.append(c); wordX.add(ar.charX.getOrElse(i) { 0.5f }) }
        }
        flush()
        // Digit runs from the English pass (Arabic model drops them).
        // Only digit runs are merged: the v6 multilingual recognizer
        // hallucinates Latin/CJK letters over Arabic script, and merging
        // whole tokens would pollute the line. Separators inside a run
        // (1,250.50 / 20/12) are kept; a lone single digit is noise, and
        // runs are only trusted when the English pass is confident
        // (true digit lines scored 0.61-0.75, hallucinated runs <=0.57
        // on the generated Arabic scenes).
        if (en != null && en.confidence >= 0.60f) {
            var run = StringBuilder()
            var runX = ArrayList<Float>()
            fun flushRun() {
                val t = run.toString().trim('.', ',', '/', '-')
                if (t.count { it.isDigit() } >= 2) {
                    val x0 = (runX.minOrNull() ?: 0f).coerceIn(0f, 1f)
                    val x1 = (runX.maxOrNull() ?: 1f).coerceIn(0f, 1f)
                    tokens.add(WordSpan(t, min(x0, x1), max(x0, x1)))
                }
                run = StringBuilder(); runX = ArrayList()
            }
            for ((i, c) in en.text.withIndex()) {
                if (c.isDigit() || (c in ".,/-" && run.isNotEmpty())) {
                    run.append(c); runX.add(en.charX.getOrElse(i) { 0.5f })
                } else flushRun()
            }
            flushRun()
        }
        // RTL line: logical order is right-to-left by x position. Widen
        // single-char spans a little so word boxes stay usable.
        val ordered = tokens.sortedByDescending { (it.x0 + it.x1) / 2f }.map { span ->
            if (span.x1 - span.x0 < 0.02f) {
                WordSpan(span.text, (span.x0 - 0.01f).coerceAtLeast(0f),
                    (span.x1 + 0.01f).coerceAtMost(1f))
            } else span
        }
        return ordered.joinToString(" ") { it.text } to ordered
    }

    private fun englishSpans(en: RecResult): List<WordSpan> {
        val spans = ArrayList<WordSpan>()
        var word = StringBuilder()
        var wordX = ArrayList<Float>()
        fun flush() {
            if (word.isNotEmpty()) {
                val x0 = (wordX.minOrNull() ?: 0f).coerceIn(0f, 1f)
                val x1 = (wordX.maxOrNull() ?: 1f).coerceIn(0f, 1f)
                spans.add(WordSpan(word.toString(), min(x0, x1),
                    max(max(x0, x1), min(x0, x1) + 0.02f).coerceAtMost(1f)))
                word = StringBuilder(); wordX = ArrayList()
            }
        }
        for ((i, c) in en.text.withIndex()) {
            if (c == ' ') flush() else { word.append(c); wordX.add(en.charX.getOrElse(i) { 0.5f }) }
        }
        flush()
        return spans
    }

    private fun recognizeLine(crop: Bitmap, quad: FloatArray, lang: String): Line? {
        val wantAr = lang != "eng"
        val wantEn = lang != "ara"
        val ar = if (wantAr) recognize("ppocr_rec_ar.tflite", "ppocr_dict_ar.txt", crop) else null
        // English pass also recovers digits inside Arabic lines.
        val en = recognizeEnglish(crop)
        val arText = ar?.text ?: ""
        val arabicChars = arText.count { isArabicChar(it) }
        val enText = en?.text?.trim() ?: ""
        // ASCII letters only: v6 hallucinates other scripts over Arabic.
        val latinChars = enText.count { it in 'a'..'z' || it in 'A'..'Z' }
        return when {
            wantAr && arabicChars >= 2 && arabicChars >= latinChars -> {
                val (text, spans) = arabicLogical(ar!!, en)
                if (text.isBlank()) null
                else Line(quad, text, true, ar.confidence.coerceIn(0f, 1f), spans)
            }
            wantEn && enText.isNotEmpty() && (en?.confidence ?: 0f) >= 0.45f ->
                Line(quad, enText, false, en!!.confidence.coerceIn(0f, 1f), englishSpans(en))
            wantAr && arText.isNotBlank() -> {
                val (text, spans) = arabicLogical(ar!!, en)
                if (text.isBlank()) null
                else Line(quad, text, true, ar.confidence.coerceIn(0f, 1f), spans)
            }
            enText.isNotEmpty() && en != null ->
                Line(quad, enText, false, en.confidence.coerceIn(0f, 1f), englishSpans(en))
            else -> null
        }
    }

    // ---------- reading order (geometric XY-cut) ----------

    private fun readingOrder(lines: List<Line>): List<Line> {
        if (lines.size <= 1) return lines
        val rtl = lines.count { it.arabic } >= lines.size / 2
        return xyCut(lines, rtl)
    }

    private fun xyCut(lines: List<Line>, rtl: Boolean): List<Line> {
        if (lines.size <= 1) return lines
        // Try a vertical cut (columns): a whitespace band no line crosses.
        val medianH = lines.map { it.height }.sorted()[lines.size / 2]
        val vCut = bestCut(lines, vertical = true)
        val hCut = bestCut(lines, vertical = false)
        if (vCut != null && vCut.second > medianH * 1.2f &&
            (hCut == null || vCut.second > hCut.second)) {
            val left = lines.filter { it.right <= vCut.first }
            val right = lines.filter { it.left >= vCut.first }
            if (left.isNotEmpty() && right.isNotEmpty() && left.size + right.size == lines.size) {
                return if (rtl) xyCut(right, rtl) + xyCut(left, rtl)
                else xyCut(left, rtl) + xyCut(right, rtl)
            }
        }
        if (hCut != null && hCut.second > medianH * 0.8f) {
            val top = lines.filter { it.bottom <= hCut.first }
            val bottom = lines.filter { it.top >= hCut.first }
            if (top.isNotEmpty() && bottom.isNotEmpty() && top.size + bottom.size == lines.size) {
                return xyCut(top, rtl) + xyCut(bottom, rtl)
            }
        }
        // Fallback: row grouping top-to-bottom, x order by direction.
        val sorted = lines.sortedBy { it.centerY }
        val rows = ArrayList<MutableList<Line>>()
        for (line in sorted) {
            val row = rows.lastOrNull()
            if (row != null && abs(line.centerY - row.first().centerY) < 0.6f * max(line.height, row.first().height)) {
                row.add(line)
            } else {
                rows.add(mutableListOf(line))
            }
        }
        return rows.flatMap { row ->
            if (rtl) row.sortedByDescending { it.right } else row.sortedBy { it.left }
        }
    }

    /** Widest whitespace band (position, width) that no line crosses. */
    private fun bestCut(lines: List<Line>, vertical: Boolean): Pair<Float, Float>? {
        val intervals = lines.map {
            if (vertical) it.left to it.right else it.top to it.bottom
        }.sortedBy { it.first }
        var mergedEnd = intervals.first().second
        var best: Pair<Float, Float>? = null
        for (i in 1 until intervals.size) {
            val (s, e) = intervals[i]
            if (s > mergedEnd) {
                val width = s - mergedEnd
                if (best == null || width > best.second) best = (mergedEnd + s) / 2f to width
            }
            if (e > mergedEnd) mergedEnd = e
        }
        return best
    }
}
