package com.scanmaster

import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.max
import kotlin.math.min

/**
 * Minimal, dependency-free .xlsx (OOXML) writer for extracted tables.
 * Produces a real workbook that opens in Excel / LibreOffice / Google
 * Sheets: inline strings, numeric cells when the text is a plain number,
 * merged cells for colspan/rowspan, a styled header row, thin borders,
 * sensible column widths, frozen header and RTL sheet view for Arabic.
 * No new permissions and no third-party library.
 */
object ExcelExport {

    data class Cell(
        val row: Int,
        val col: Int,
        val rowSpan: Int = 1,
        val colSpan: Int = 1,
        val text: String = "",
        val header: Boolean = false
    )

    /**
     * Write [cells] as one sheet. Returns true on success; never throws.
     * [rtl] flips the sheet view (Arabic tables read right-to-left).
     */
    fun writeXlsx(file: File, cells: List<Cell>, sheetName: String, rtl: Boolean): Boolean {
        return try {
            val rows = (cells.maxOfOrNull { it.row + it.rowSpan } ?: 0).coerceAtLeast(1)
            val cols = (cells.maxOfOrNull { it.col + it.colSpan } ?: 0).coerceAtLeast(1)
            val byPos = HashMap<Pair<Int, Int>, Cell>()
            for (cell in cells) byPos[cell.row to cell.col] = cell
            // Positions covered by a merge (not the anchor) emit no cell.
            val covered = HashSet<Pair<Int, Int>>()
            for (cell in cells) {
                for (r in cell.row until cell.row + cell.rowSpan) {
                    for (c in cell.col until cell.col + cell.colSpan) {
                        if (r != cell.row || c != cell.col) covered.add(r to c)
                    }
                }
            }
            val merges = cells.filter { it.rowSpan > 1 || it.colSpan > 1 }
            val sheet = sheetXml(byPos, covered, merges, rows, cols, rtl)
            val safeSheet = sheetName.replace(Regex("[\\\\/?*\\[\\]:]"), " ")
                .trim().take(31).ifEmpty { "Table" }
            ZipOutputStream(FileOutputStream(file)).use { zip ->
                fun add(name: String, content: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                add("[Content_Types].xml", contentTypesXml())
                add("_rels/.rels", relsXml())
                add("xl/workbook.xml", workbookXml(safeSheet))
                add("xl/_rels/workbook.xml.rels", workbookRelsXml())
                add("xl/styles.xml", stylesXml())
                add("xl/worksheets/sheet1.xml", sheet)
                add("docProps/core.xml", coreXml())
            }
            file.length() > 0
        } catch (t: Throwable) {
            false
        }
    }

    /** Convenience: plain grid (row-major texts) with optional header row. */
    fun writeGridXlsx(
        file: File, grid: List<List<String>>, sheetName: String,
        rtl: Boolean, headerFirstRow: Boolean = true
    ): Boolean {
        val cells = ArrayList<Cell>()
        for ((r, row) in grid.withIndex()) {
            for ((c, text) in row.withIndex()) {
                cells.add(Cell(r, c, 1, 1, text, header = headerFirstRow && r == 0))
            }
        }
        return writeXlsx(file, cells, sheetName, rtl)
    }

    // ---------- sheet ----------

    private fun colName(col: Int): String {
        var n = col + 1
        val sb = StringBuilder()
        while (n > 0) {
            val rem = (n - 1) % 26
            sb.append('A' + rem)
            n = (n - 1) / 26
        }
        return sb.reverse().toString()
    }

    private fun cellRef(row: Int, col: Int): String = colName(col) + (row + 1).toString()

    /** Arabic-Indic / Eastern digits and thousands separators -> plain. */
    private fun normalizeNumberText(text: String): String {
        val sb = StringBuilder()
        for (c in text.trim()) {
            when (c) {
                in '٠'..'٩' -> sb.append('0' + (c - '٠'))
                in '۰'..'۹' -> sb.append('0' + (c - '۰'))
                '٫' -> sb.append('.')
                '٬', ',', ' ' -> Unit // thousands separators
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    /** Numeric value when the whole cell is a plain number, else null. */
    private fun numericValue(text: String): String? {
        val t = normalizeNumberText(text)
        if (t.isEmpty()) return null
        // Keep identifiers with leading zeros (e.g. 0123) as text.
        val intPart = t.removePrefix("-").removePrefix("+").substringBefore('.')
        if (intPart.length > 1 && intPart.startsWith("0")) return null
        if (!t.matches(Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)"))) return null
        val value = t.toDoubleOrNull() ?: return null
        if (value.isNaN() || value.isInfinite()) return null
        return if (value == value.toLong().toDouble() && abs(value) < 1e15) {
            value.toLong().toString()
        } else {
            value.toString()
        }
    }

    private fun abs(v: Double): Double = if (v < 0) -v else v

    private fun esc(s: String): String {
        val sb = StringBuilder()
        for (c in s) {
            when (c) {
                '&' -> sb.append("&amp;")
                '<' -> sb.append("&lt;")
                '>' -> sb.append("&gt;")
                '"' -> sb.append("&quot;")
                '\'' -> sb.append("&apos;")
                '\n', '\r', '\t' -> sb.append(c)
                else -> if (c.code >= 0x20) sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun sheetXml(
        byPos: Map<Pair<Int, Int>, Cell>,
        covered: Set<Pair<Int, Int>>,
        merges: List<Cell>,
        rows: Int,
        cols: Int,
        rtl: Boolean
    ): String {
        // Column widths from the longest text in each column.
        val widths = IntArray(cols) { 10 }
        for (cell in byPos.values) {
            val perCol = (cell.text.length / max(1, cell.colSpan)) + 2
            for (c in cell.col until min(cols, cell.col + cell.colSpan)) {
                widths[c] = max(widths[c], min(42, perCol))
            }
        }
        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
        sb.append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">")
        sb.append("<sheetPr><pageSetUpPr fitToPage=\"1\"/></sheetPr>")
        sb.append("<sheetViews><sheetView workbookViewId=\"0\"")
        if (rtl) sb.append(" rightToLeft=\"1\"")
        sb.append("><pane ySplit=\"1\" topLeftCell=\"A2\" activePane=\"bottomLeft\" state=\"frozen\"/>")
        sb.append("<selection pane=\"bottomLeft\" activeCell=\"A2\" sqref=\"A2\"/>")
        sb.append("</sheetView></sheetViews>")
        sb.append("<sheetFormatPr defaultRowHeight=\"18\"/>")
        sb.append("<cols>")
        for (c in 0 until cols) {
            sb.append("<col min=\"${c + 1}\" max=\"${c + 1}\" width=\"${widths[c]}\" customWidth=\"1\"/>")
        }
        sb.append("</cols>")
        sb.append("<sheetData>")
        for (r in 0 until rows) {
            sb.append("<row r=\"${r + 1}\">")
            for (c in 0 until cols) {
                if ((r to c) in covered) continue
                val cell = byPos[r to c]
                val ref = cellRef(r, c)
                val style = if (cell?.header == true) 1 else 0
                val text = cell?.text?.trim().orEmpty()
                val number = if (text.isEmpty()) null else numericValue(text)
                when {
                    text.isEmpty() -> sb.append("<c r=\"$ref\" s=\"$style\"/>")
                    number != null -> sb.append("<c r=\"$ref\" s=\"$style\"><v>$number</v></c>")
                    else -> sb.append(
                        "<c r=\"$ref\" s=\"$style\" t=\"inlineStr\"><is>" +
                            "<t xml:space=\"preserve\">${esc(text)}</t></is></c>"
                    )
                }
            }
            sb.append("</row>")
        }
        sb.append("</sheetData>")
        if (merges.isNotEmpty()) {
            sb.append("<mergeCells count=\"${merges.size}\">")
            for (cell in merges) {
                val from = cellRef(cell.row, cell.col)
                val to = cellRef(cell.row + cell.rowSpan - 1, cell.col + cell.colSpan - 1)
                sb.append("<mergeCell ref=\"$from:$to\"/>")
            }
            sb.append("</mergeCells>")
        }
        sb.append("<pageSetup orientation=\"landscape\" paperSize=\"9\" fitToWidth=\"1\" fitToHeight=\"0\"/>")
        sb.append("</worksheet>")
        return sb.toString()
    }

    // ---------- package parts ----------

    private fun contentTypesXml(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">" +
            "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>" +
            "<Default Extension=\"xml\" ContentType=\"application/xml\"/>" +
            "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>" +
            "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>" +
            "<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>" +
            "<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>" +
            "</Types>"

    private fun relsXml(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>" +
            "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>" +
            "</Relationships>"

    private fun workbookXml(sheetName: String): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" " +
            "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">" +
            "<sheets><sheet name=\"${esc(sheetName)}\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>"

    private fun workbookRelsXml(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">" +
            "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
            "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>" +
            "</Relationships>"

    private fun stylesXml(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">" +
            "<fonts count=\"2\">" +
            "<font><sz val=\"11\"/><name val=\"Calibri\"/></font>" +
            "<font><b/><sz val=\"11\"/><color rgb=\"FF1F3864\"/><name val=\"Calibri\"/></font>" +
            "</fonts>" +
            "<fills count=\"3\">" +
            "<fill><patternFill patternType=\"none\"/></fill>" +
            "<fill><patternFill patternType=\"gray125\"/></fill>" +
            "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFD9E2F3\"/>" +
            "<bgColor rgb=\"FFD9E2F3\"/></patternFill></fill>" +
            "</fills>" +
            "<borders count=\"2\">" +
            "<border><left/><right/><top/><bottom/><diagonal/></border>" +
            "<border>" +
            "<left style=\"thin\"><color rgb=\"FFB4C6E7\"/></left>" +
            "<right style=\"thin\"><color rgb=\"FFB4C6E7\"/></right>" +
            "<top style=\"thin\"><color rgb=\"FFB4C6E7\"/></top>" +
            "<bottom style=\"thin\"><color rgb=\"FFB4C6E7\"/></bottom>" +
            "<diagonal/></border>" +
            "</borders>" +
            "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>" +
            "<cellXfs count=\"2\">" +
            "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\" " +
            "applyAlignment=\"1\"><alignment vertical=\"center\" wrapText=\"1\"/></xf>" +
            "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" " +
            "applyFill=\"1\" applyBorder=\"1\" applyAlignment=\"1\">" +
            "<alignment horizontal=\"center\" vertical=\"center\" wrapText=\"1\"/></xf>" +
            "</cellXfs>" +
            "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>" +
            "</styleSheet>"

    private fun coreXml(): String =
        "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n" +
            "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" " +
            "xmlns:dc=\"http://purl.org/dc/elements/1.1/\">" +
            "<dc:title>Advanced Cam Scan table</dc:title>" +
            "<dc:creator>Advanced Cam Scan</dc:creator></cp:coreProperties>"
}
