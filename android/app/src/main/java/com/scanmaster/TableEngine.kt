package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Table structure recognition with SLANet_plus (PaddlePaddle/PaddleOCR,
 * Apache-2.0, official model converted ONNX -> TFLite, bundled as
 * assets/slanet_plus.tflite) fused with the existing PP-OCRv5 word boxes:
 * SLANet_plus predicts the HTML structure tokens + cell quads, PP-OCRv5
 * supplies the text, and each OCR word is assigned to the cell containing
 * its centre. The result feeds ExcelExport for a real .xlsx.
 *
 * Model contract (fixed shapes, verified against the official ONNX):
 *   input  x            [1, 488, 488, 3] NHWC float32, BGR, ImageNet
 *                       mean/std, longest side resized to 488 then
 *                       zero-padded (official ResizeTableImage +
 *                       NormalizeImage + PaddingTableImage pipeline)
 *   output fetch_name_0 [1, 501, 8]  cell quads (xyxyxyxy, normalised to
 *                       the padded square; scaled back by max(w,h))
 *   output fetch_name_1 [1, 501, 50] structure token probabilities
 *                       (sos, 48 structure tokens, eos)
 *
 * Lazy loading only (never at app launch), Throwable-guarded like
 * PpOcrEngine: any model failure falls back to a geometric grid built
 * from OCR word positions, and a page with no assignable OCR text is
 * reported as found=false instead of hallucinating a table.
 */
object TableEngine {

    private const val SIZE = 488
    private const val MAX_TOKENS = 501
    private const val ASSET = "slanet_plus.tflite"

    // merge_no_span_structure=true dictionary with sos/eos (50 classes),
    // exactly as in the official inference.yml + TableLabelDecode.
    private val TOKENS: List<String> = listOf(
        "sos", "<thead>", "</thead>", "<tbody>", "</tbody>", "<tr>", "</tr>",
        "<td", ">", "</td>"
    ) + (2..20).map { " colspan=\"$it\"" } +
        (2..20).map { " rowspan=\"$it\"" } +
        listOf("<td></td>", "eos")

    data class Cell(
        val row: Int,
        val col: Int,
        val rowSpan: Int,
        val colSpan: Int,
        val text: String,
        val header: Boolean,
        // Normalised page box (0..1, origin top-left).
        val x: Float, val y: Float, val w: Float, val h: Float
    )

    data class TableResult(
        val found: Boolean,
        val engine: String, // "slanet_plus" or "geometric-fallback"
        val score: Float,
        val rows: Int,
        val cols: Int,
        val cells: List<Cell>,
        val grid: List<List<String>>,
        val html: String,
        val rtl: Boolean
    )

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
    private fun interpreter(): Interpreter? {
        interpreter?.let { return it }
        if (failed) return null
        val ctx = appContext ?: return null
        // XNNPACK first, plain CPU retry (same policy as PpOcrEngine).
        for (xnnpack in listOf(true, false)) {
            try {
                val fd = ctx.assets.openFd(ASSET)
                val buffer = FileInputStream(fd.fileDescriptor).channel.map(
                    FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength
                )
                val options = Interpreter.Options().apply {
                    setNumThreads(4)
                    setUseXNNPACK(xnnpack)
                }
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
     * Extract a table from a page bitmap. [lang] is "ara", "eng" or
     * "ara+eng" (passed to PP-OCRv5). Never throws; check [TableResult.found].
     */
    @Synchronized
    fun extract(bitmap: Bitmap, lang: String): TableResult {
        val empty = TableResult(false, "none", 0f, 0, 0, emptyList(), emptyList(), "", false)
        return try {
            val words = try {
                PpOcrEngine.init(appContext ?: return empty)
                PpOcrEngine.ocrStructured(bitmap, lang)
                    ?.flatMap { it.words }
                    ?.filter { it.text.isNotBlank() }
                    ?: emptyList()
            } catch (t: Throwable) {
                emptyList()
            }
            val rtl = words.any { w -> w.text.any { it.code in 0x0600..0x06FF } } ||
                lang.startsWith("ara")
            val sla = try {
                runSlanet(bitmap)
            } catch (t: Throwable) {
                dropInterpreter()
                null
            }
            if (sla != null && sla.score >= 0.5f) {
                val filled = assignWords(sla.cells, words, rtl)
                val result = finish("slanet_plus", sla.score, filled, rtl)
                if (result.found) return result
                // Structure looked like a table but no OCR text landed in
                // it (blank page hallucination): try the geometric grid,
                // which is driven by real words only.
                val geo = geometricGrid(words, rtl)
                if (geo != null) return geo
                return result // found=false, structure kept for diagnostics
            }
            geometricGrid(words, rtl) ?: empty.copy(rtl = rtl)
        } catch (t: Throwable) {
            empty
        }
    }

    // ---------- SLANet_plus inference ----------

    private class SlaRaw(val score: Float, val cells: List<Cell>)

    private fun runSlanet(bitmap: Bitmap): SlaRaw? {
        val interp = interpreter() ?: return null
        val w0 = bitmap.width
        val h0 = bitmap.height
        if (w0 < 8 || h0 < 8) return null
        // Official preprocessing: longest side -> 488 (truncating resize),
        // BGR ImageNet normalisation, zero pad to 488x488.
        val ratio = SIZE.toFloat() / max(w0, h0)
        val rw = max(1, (w0 * ratio).toInt())
        val rh = max(1, (h0 * ratio).toInt())
        val canvasBmp = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(canvasBmp)
        canvas.drawColor(Color.BLACK) // padding area; overwritten below by
        // normalised zeros via the input buffer default, so only the
        // resized image region is written into the tensor.
        canvas.drawBitmap(
            bitmap, null, android.graphics.Rect(0, 0, rw, rh),
            Paint(Paint.FILTER_BITMAP_FLAG)
        )
        val px = IntArray(SIZE * SIZE)
        canvasBmp.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
        canvasBmp.recycle()

        val mean = floatArrayOf(0.485f, 0.456f, 0.406f)
        val std = floatArrayOf(0.229f, 0.224f, 0.225f)
        val input = ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4)
            .order(ByteOrder.nativeOrder())
        for (y in 0 until SIZE) {
            for (x in 0 until SIZE) {
                if (x < rw && y < rh) {
                    val c = px[y * SIZE + x]
                    input.putFloat(((c and 0xFF) / 255f - mean[0]) / std[0])          // B
                    input.putFloat((((c shr 8) and 0xFF) / 255f - mean[1]) / std[1]) // G
                    input.putFloat((((c shr 16) and 0xFF) / 255f - mean[2]) / std[2]) // R
                } else {
                    input.putFloat(0f); input.putFloat(0f); input.putFloat(0f)
                }
            }
        }
        input.rewind()
        val locOut = ByteBuffer.allocateDirect(MAX_TOKENS * 8 * 4)
            .order(ByteOrder.nativeOrder())
        val probOut = ByteBuffer.allocateDirect(MAX_TOKENS * TOKENS.size * 4)
            .order(ByteOrder.nativeOrder())
        // Output order is fixed by the converted graph (loc, probs), but
        // verify by tensor shape so a future reconversion cannot swap them.
        val outputs = HashMap<Int, Any>()
        var locIndex = 0
        var probIndex = 1
        try {
            for (i in 0 until interp.outputTensorCount) {
                val shape = interp.getOutputTensor(i).shape()
                if (shape.size == 3 && shape[2] == 8) locIndex = i
                if (shape.size == 3 && shape[2] == TOKENS.size) probIndex = i
            }
        } catch (t: Throwable) {
        }
        outputs[locIndex] = locOut
        outputs[probIndex] = probOut
        interp.runForMultipleInputsOutputs(arrayOf<Any>(input), outputs)
        locOut.rewind(); probOut.rewind()
        val loc = FloatArray(MAX_TOKENS * 8)
        locOut.asFloatBuffer().get(loc)
        val probs = FloatArray(MAX_TOKENS * TOKENS.size)
        probOut.asFloatBuffer().get(probs)
        return decodeStructure(loc, probs, w0, h0)
    }

    /** Token sequence + cell quads -> placed grid cells (text empty). */
    private fun decodeStructure(
        loc: FloatArray, probs: FloatArray, pageW: Int, pageH: Int
    ): SlaRaw? {
        val tokens = ArrayList<String>()
        val boxes = ArrayList<FloatArray>() // normalised x,y,w,h per cell token
        var scoreSum = 0f
        var scoreCount = 0
        val maxSide = max(pageW, pageH).toFloat()
        for (t in 0 until MAX_TOKENS) {
            var best = 0
            var bestV = -Float.MAX_VALUE
            val base = t * TOKENS.size
            for (c in TOKENS.indices) {
                val v = probs[base + c]
                if (v > bestV) { bestV = v; best = c }
            }
            if (t > 0 && best == TOKENS.size - 1) break // eos
            if (best == 0 || best == TOKENS.size - 1) continue // sos/eos
            val token = TOKENS[best]
            tokens.add(token)
            scoreSum += bestV
            scoreCount++
            if (token == "<td></td>" || token == "<td") {
                val q = FloatArray(8)
                for (k in 0 until 8) q[k] = loc[t * 8 + k]
                // Quad is normalised to the padded square; official decode
                // scales x and y by max(w,h) back to page pixels.
                var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
                var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
                for (k in 0 until 4) {
                    val x = q[k * 2] * maxSide / pageW
                    val y = q[k * 2 + 1] * maxSide / pageH
                    minX = min(minX, x); maxX = max(maxX, x)
                    minY = min(minY, y); maxY = max(maxY, y)
                }
                boxes.add(
                    floatArrayOf(
                        minX.coerceIn(0f, 1f), minY.coerceIn(0f, 1f),
                        (maxX - minX).coerceIn(0.001f, 1f),
                        (maxY - minY).coerceIn(0.001f, 1f)
                    )
                )
            }
        }
        if (tokens.isEmpty() || boxes.isEmpty()) return null
        val score = if (scoreCount == 0) 0f else scoreSum / scoreCount
        val cells = placeCells(tokens, boxes)
        if (cells.isEmpty()) return null
        return SlaRaw(score, cells)
    }

    /**
     * Walk the structure tokens with an occupancy grid so colspan/rowspan
     * cells land in the right row/column. Cell boxes are consumed in token
     * order, matching the model's loc head.
     */
    private fun placeCells(tokens: List<String>, boxes: List<FloatArray>): List<Cell> {
        val cells = ArrayList<Cell>()
        val occupied = HashSet<Pair<Int, Int>>()
        var row = -1
        var col = 0
        var inThead = false
        var boxIndex = 0
        var i = 0
        while (i < tokens.size) {
            when (val token = tokens[i]) {
                "<thead>" -> inThead = true
                "</thead>" -> inThead = false
                "<tr>" -> { row++; col = 0 }
                "<td></td>", "<td" -> {
                    if (row < 0) { row = 0; col = 0 }
                    var rowSpan = 1
                    var colSpan = 1
                    if (token == "<td") {
                        // Attribute tokens follow until '>'.
                        var j = i + 1
                        while (j < tokens.size && tokens[j] != ">") {
                            val attr = tokens[j].trim()
                            when {
                                attr.startsWith("colspan") ->
                                    colSpan = attr.substringAfter('"').substringBefore('"')
                                        .toIntOrNull()?.coerceIn(1, 20) ?: 1
                                attr.startsWith("rowspan") ->
                                    rowSpan = attr.substringAfter('"').substringBefore('"')
                                        .toIntOrNull()?.coerceIn(1, 20) ?: 1
                            }
                            j++
                        }
                        i = j // land on '>' (or end); loop step moves past it
                    }
                    while ((row to col) in occupied) col++
                    val box = boxes.getOrNull(boxIndex) ?: floatArrayOf(0f, 0f, 0f, 0f)
                    boxIndex++
                    cells.add(
                        Cell(
                            row, col, rowSpan, colSpan, "", inThead,
                            box[0], box[1], box[2], box[3]
                        )
                    )
                    for (r in row until row + rowSpan) {
                        for (c in col until col + colSpan) occupied.add(r to c)
                    }
                    col += colSpan
                }
                else -> Unit // tbody/tr closers and stray tokens
            }
            i++
        }
        return cells
    }

    // ---------- OCR word assignment ----------

    private fun assignWords(
        cells: List<Cell>, words: List<PpOcrEngine.OcrWord>, rtl: Boolean
    ): List<Cell> {
        if (words.isEmpty() || cells.isEmpty()) return cells
        val perCell = HashMap<Int, MutableList<PpOcrEngine.OcrWord>>()
        for (word in words) {
            val cx = word.x + word.w / 2f
            val cy = word.y + word.h / 2f
            var bestIdx = -1
            var bestArea = Float.MAX_VALUE
            for ((idx, cell) in cells.withIndex()) {
                if (cell.w <= 0f || cell.h <= 0f) continue
                if (cx >= cell.x && cx <= cell.x + cell.w &&
                    cy >= cell.y && cy <= cell.y + cell.h
                ) {
                    val area = cell.w * cell.h
                    if (area < bestArea) { bestArea = area; bestIdx = idx }
                }
            }
            if (bestIdx < 0) {
                // Nearest cell centre within a small margin (box jitter).
                var bestDist = Float.MAX_VALUE
                for ((idx, cell) in cells.withIndex()) {
                    if (cell.w <= 0f || cell.h <= 0f) continue
                    val dx = cx - (cell.x + cell.w / 2f)
                    val dy = cy - (cell.y + cell.h / 2f)
                    val dist = dx * dx + dy * dy
                    val reach = max(cell.w, cell.h)
                    if (dist < bestDist && dist < reach * reach) {
                        bestDist = dist; bestIdx = idx
                    }
                }
            }
            if (bestIdx >= 0) perCell.getOrPut(bestIdx) { ArrayList() }.add(word)
        }
        return cells.mapIndexed { idx, cell ->
            val cellWords = perCell[idx].orEmpty()
            if (cellWords.isEmpty()) cell else cell.copy(text = joinWords(cellWords, rtl))
        }
    }

    /** Reading order inside a cell: lines top-to-bottom, x by direction. */
    private fun joinWords(words: List<PpOcrEngine.OcrWord>, rtl: Boolean): String {
        val sorted = words.sortedBy { it.y + it.h / 2f }
        val lines = ArrayList<MutableList<PpOcrEngine.OcrWord>>()
        for (word in sorted) {
            val cy = word.y + word.h / 2f
            val line = lines.lastOrNull()
            val lineCy = line?.firstOrNull()?.let { it.y + it.h / 2f }
            if (line != null && lineCy != null &&
                abs(cy - lineCy) < 0.6f * max(word.h, line.first().h)
            ) {
                line.add(word)
            } else {
                lines.add(mutableListOf(word))
            }
        }
        return lines.joinToString(" ") { line ->
            val ordered = if (rtl) line.sortedByDescending { it.x } else line.sortedBy { it.x }
            ordered.joinToString(" ") { it.text.trim() }
        }.trim()
    }

    // ---------- geometric fallback (OCR words only) ----------

    private fun geometricGrid(words: List<PpOcrEngine.OcrWord>, rtl: Boolean): TableResult? {
        if (words.size < 4) return null
        // Rows: cluster by centre-y.
        val sorted = words.sortedBy { it.y + it.h / 2f }
        val rowGroups = ArrayList<MutableList<PpOcrEngine.OcrWord>>()
        for (word in sorted) {
            val cy = word.y + word.h / 2f
            val group = rowGroups.lastOrNull()
            val groupCy = group?.map { it.y + it.h / 2f }?.average()?.toFloat()
            if (group != null && groupCy != null &&
                abs(cy - groupCy) < 0.7f * max(word.h, group.first().h)
            ) {
                group.add(word)
            } else {
                rowGroups.add(mutableListOf(word))
            }
        }
        if (rowGroups.size < 2) return null
        // Columns: cluster word left edges (right edges for RTL) across rows.
        val anchors = words.map { if (rtl) it.x + it.w else it.x }.sorted()
        val colCenters = ArrayList<Float>()
        for (a in anchors) {
            val last = colCenters.lastOrNull()
            if (last == null || abs(a - last) > 0.06f) colCenters.add(a)
            else colCenters[colCenters.size - 1] = (last + a) / 2f
        }
        if (colCenters.size < 2) return null
        val cols = colCenters.size
        fun colOf(word: PpOcrEngine.OcrWord): Int {
            val anchor = if (rtl) word.x + word.w else word.x
            var best = 0
            var bestDist = Float.MAX_VALUE
            for ((i, center) in colCenters.withIndex()) {
                val d = abs(anchor - center)
                if (d < bestDist) { bestDist = d; best = i }
            }
            // RTL: first visual column on the right is logical column 0.
            return if (rtl) cols - 1 - best else best
        }
        val cells = ArrayList<Cell>()
        for ((r, group) in rowGroups.withIndex()) {
            val byCol = group.groupBy { colOf(it) }
            for (c in 0 until cols) {
                val cellWords = byCol[c].orEmpty()
                val x = cellWords.minOfOrNull { it.x } ?: 0f
                val y = cellWords.minOfOrNull { it.y } ?: (group.first().y)
                val right = cellWords.maxOfOrNull { it.x + it.w } ?: x
                val bottom = cellWords.maxOfOrNull { it.y + it.h } ?: (y + group.first().h)
                cells.add(
                    Cell(
                        r, c, 1, 1,
                        if (cellWords.isEmpty()) "" else joinWords(cellWords, rtl),
                        r == 0, x, y, max(0f, right - x), max(0f, bottom - y)
                    )
                )
            }
        }
        return finish("geometric-fallback", 0.5f, cells, rtl)
    }

    // ---------- result assembly ----------

    private fun finish(
        engine: String, score: Float, cellsIn: List<Cell>, rtl: Boolean
    ): TableResult {
        if (cellsIn.isEmpty()) {
            return TableResult(false, engine, score, 0, 0, emptyList(), emptyList(), "", rtl)
        }
        val rows = cellsIn.maxOf { it.row + it.rowSpan }
        val cols = cellsIn.maxOf { it.col + it.colSpan }
        // Header: thead cells if the model marked any, else the first row.
        val hasThead = cellsIn.any { it.header }
        val cells = cellsIn.map { cell ->
            if (!hasThead && cell.row == 0 && rows > 1) cell.copy(header = true) else cell
        }
        val grid = MutableList(rows) { MutableList(cols) { "" } }
        for (cell in cells) {
            if (cell.row in 0 until rows && cell.col in 0 until cols) {
                grid[cell.row][cell.col] = cell.text
            }
        }
        val filled = cells.count { it.text.isNotBlank() }
        val found = cells.size >= 4 && rows >= 2 && cols >= 2 &&
            filled >= 2 && filled.toFloat() / cells.size >= 0.2f
        return TableResult(
            found, engine, score, rows, cols, cells,
            grid.map { it.toList() }, buildHtml(cells, rows), rtl
        )
    }

    private fun escHtml(s: String): String = s
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;")

    private fun buildHtml(cells: List<Cell>, rows: Int): String {
        val byRow = cells.groupBy { it.row }
        val sb = StringBuilder()
        sb.append("<table>")
        for (r in 0 until rows) {
            val rowCells = byRow[r].orEmpty().sortedBy { it.col }
            if (rowCells.isEmpty()) continue
            sb.append("<tr>")
            for (cell in rowCells) {
                val tag = if (cell.header) "th" else "td"
                sb.append("<").append(tag)
                if (cell.colSpan > 1) sb.append(" colspan=\"${cell.colSpan}\"")
                if (cell.rowSpan > 1) sb.append(" rowspan=\"${cell.rowSpan}\"")
                sb.append(">").append(escHtml(cell.text))
                sb.append("</").append(tag).append(">")
            }
            sb.append("</tr>")
        }
        sb.append("</table>")
        return sb.toString()
    }

    fun toExcelCells(result: TableResult): List<ExcelExport.Cell> =
        result.cells.map {
            ExcelExport.Cell(it.row, it.col, it.rowSpan, it.colSpan, it.text, it.header)
        }

    // ---------- JSON ----------

    private fun esc(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        return sb.toString()
    }

    fun toJson(result: TableResult, xlsxPath: String = ""): String {
        val sb = StringBuilder()
        sb.append("{")
        sb.append("\"found\":").append(result.found)
        sb.append(",\"engine\":\"").append(esc(result.engine)).append('"')
        sb.append(",\"score\":").append(result.score)
        sb.append(",\"rows\":").append(result.rows)
        sb.append(",\"cols\":").append(result.cols)
        sb.append(",\"rtl\":").append(result.rtl)
        if (xlsxPath.isNotEmpty()) {
            sb.append(",\"xlsxPath\":\"").append(esc(xlsxPath)).append('"')
        }
        sb.append(",\"html\":\"").append(esc(result.html)).append('"')
        sb.append(",\"grid\":[")
        sb.append(result.grid.joinToString(",") { row ->
            "[" + row.joinToString(",") { "\"${esc(it)}\"" } + "]"
        })
        sb.append("]")
        sb.append(",\"cells\":[")
        sb.append(result.cells.joinToString(",") { c ->
            "{\"row\":${c.row},\"col\":${c.col},\"rowSpan\":${c.rowSpan}," +
                "\"colSpan\":${c.colSpan},\"header\":${c.header}," +
                "\"text\":\"${esc(c.text)}\"," +
                "\"x\":${c.x},\"y\":${c.y},\"w\":${c.w},\"h\":${c.h}}"
        })
        sb.append("]}")
        return sb.toString()
    }
}
