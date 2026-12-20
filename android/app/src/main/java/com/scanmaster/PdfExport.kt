package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.max
import kotlin.math.min

/**
 * Original PDF writer (no third-party PDF library):
 * - page images embedded as JPEG (DCTDecode)
 * - invisible, selectable/searchable text layer (render mode 3) built from
 *   OCR word boxes, with an embedded Tajawal subset font (Identity-H
 *   CIDFontType2 + ToUnicode) so Arabic and English extract in logical
 *   reading order in external readers
 * - optional real password protection: PDF Standard Security handler
 *   V=4 / R=4, AES-128 (AESV2) encryption of every string and stream,
 *   verified to open with the password in poppler-based readers.
 *
 * Arabic note: glyphs of an Arabic word are emitted in visual order
 * (right-to-left), which is how PDF readers reconstruct logical RTL text
 * on copy/search. Words themselves are emitted in reading order.
 */
object PdfExport {

    data class Word(
        val text: String,
        val confidence: Float,
        // normalized page coordinates, origin top-left, 0..1
        val x: Float, val y: Float, val w: Float, val h: Float
    )

    data class Page(
        val bitmap: Bitmap,
        val words: List<Word>,
        val pageWidthPt: Int,
        val pageHeightPt: Int,
        val marginPt: Float
    )

    // ---------------- embedded font (Tajawal, OFL) ----------------

    private class FontInfo(
        val bytes: ByteArray,
        val cmap: Map<Int, Int>,
        val widths: IntArray,
        val unitsPerEm: Int,
        val ascent: Int,
        val descent: Int
    )

    @Volatile private var cachedFont: FontInfo? = null

    private fun font(context: Context): FontInfo? {
        cachedFont?.let { return it }
        return try {
            val bytes = context.assets.open("fonts/Tajawal-Regular.ttf").readBytes()
            val info = parseTtf(bytes)
            cachedFont = info
            info
        } catch (t: Throwable) {
            null
        }
    }

    private fun u16(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 8) or (b[o + 1].toInt() and 0xFF)

    private fun i16(b: ByteArray, o: Int): Int = u16(b, o).toShort().toInt()

    private fun u32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)

    private fun parseTtf(b: ByteArray): FontInfo {
        val tables = HashMap<String, Int>()
        val count = u16(b, 4)
        for (i in 0 until count) {
            val o = 12 + i * 16
            tables[String(b, o, 4, Charsets.US_ASCII)] = u32(b, o + 8)
        }
        val cmapOff = tables.getValue("cmap")
        var sub = -1
        val subCount = u16(b, cmapOff + 2)
        for (i in 0 until subCount) {
            val platform = u16(b, cmapOff + 4 + i * 8)
            val off = u32(b, cmapOff + 8 + i * 8)
            if (u16(b, cmapOff + off) == 4 && (platform == 0 || platform == 3)) {
                sub = cmapOff + off
                if (platform == 3) break
            }
        }
        require(sub >= 0) { "no format-4 cmap" }
        val segCount = u16(b, sub + 6) / 2
        val endOff = sub + 14
        val startOff = endOff + segCount * 2 + 2
        val deltaOff = startOff + segCount * 2
        val rangeOff = deltaOff + segCount * 2
        val cmap = HashMap<Int, Int>()
        for (i in 0 until segCount) {
            val end = u16(b, endOff + i * 2)
            val start = u16(b, startOff + i * 2)
            val delta = i16(b, deltaOff + i * 2)
            val ro = u16(b, rangeOff + i * 2)
            var c = start
            while (c <= min(end, 0xFFFE)) {
                var gid: Int
                if (ro == 0) {
                    gid = (c + delta) and 0xFFFF
                } else {
                    gid = u16(b, rangeOff + i * 2 + ro + 2 * (c - start))
                    if (gid != 0) gid = (gid + delta) and 0xFFFF
                }
                if (gid != 0) cmap[c] = gid
                c++
            }
        }
        val numGlyphs = u16(b, tables.getValue("maxp") + 4)
        val hhea = tables.getValue("hhea")
        val hMetrics = u16(b, hhea + 34)
        val hmtx = tables.getValue("hmtx")
        val widths = IntArray(numGlyphs) { g -> u16(b, hmtx + min(g, hMetrics - 1) * 4) }
        val upem = u16(b, tables.getValue("head") + 18)
        return FontInfo(b, cmap, widths, upem, i16(b, hhea + 4), i16(b, hhea + 6))
    }

    private fun isArabic(c: Char): Boolean =
        c.code in 0x0600..0x06FF || c.code in 0x0750..0x077F ||
            c.code in 0x08A0..0x08FF || c.code in 0xFB50..0xFDFF || c.code in 0xFE70..0xFEFF

    /**
     * Glyph sequence for one word in visual order: Arabic runs are reversed
     * char-by-char and run order flips when the word contains Arabic, while
     * embedded digit/Latin runs keep their internal order.
     */
    private fun visualOrder(word: String): String {
        if (word.none { isArabic(it) }) return word
        val runs = ArrayList<Pair<Boolean, String>>()
        val sb = StringBuilder()
        var curArabic: Boolean? = null
        fun flush() {
            if (sb.isNotEmpty()) {
                runs.add((curArabic ?: false) to sb.toString())
                sb.setLength(0)
            }
        }
        for (c in word) {
            val ar = isArabic(c)
            if (curArabic != null && ar != curArabic) flush()
            curArabic = ar
            sb.append(c)
        }
        flush()
        return runs.reversed().joinToString("") { (ar, text) ->
            if (ar) text.reversed() else text
        }
    }

    // ---------------- PDF standard security (AESV2, R=4) ----------------

    private val PADDING = byteArrayOf(
        0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
        0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
        0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
        0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
    )

    // print + copy + annotate + fill + accessibility + assemble + HQ print,
    // modify denied. High bits set as required by the spec.
    private const val PERMISSIONS = -3084

    private fun md5(vararg parts: ByteArray): ByteArray {
        val d = MessageDigest.getInstance("MD5")
        for (p in parts) d.update(p)
        return d.digest()
    }

    private fun padPassword(pw: ByteArray): ByteArray {
        val out = ByteArray(32)
        val n = min(pw.size, 32)
        System.arraycopy(pw, 0, out, 0, n)
        System.arraycopy(PADDING, 0, out, n, 32 - n)
        return out
    }

    private fun rc4(key: ByteArray, data: ByteArray): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (key[i % key.size].toInt() and 0xFF)) and 0xFF
            val tmp = s[i]; s[i] = s[j]; s[j] = tmp
        }
        val out = ByteArray(data.size)
        var a = 0
        var b = 0
        for (n in data.indices) {
            a = (a + 1) and 0xFF
            b = (b + s[a]) and 0xFF
            val tmp = s[a]; s[a] = s[b]; s[b] = tmp
            out[n] = (data[n].toInt() xor s[(s[a] + s[b]) and 0xFF]).toByte()
        }
        return out
    }

    private class Encryption(
        val oValue: ByteArray,
        val uValue: ByteArray,
        val fileKey: ByteArray,
        val fileId: ByteArray
    )

    private fun computeEncryption(password: String): Encryption {
        // PDF passwords are byte strings; use UTF-8 bytes (readers that ask
        // for the password pass the typed bytes through). Owner password is
        // derived distinctly so the user password alone opens the file.
        val userPw = password.toByteArray(Charsets.UTF_8)
        val ownerPw = (password + "\u0001owner").toByteArray(Charsets.UTF_8)
        val fileId = md5(
            "AdvancedCamScan".toByteArray(Charsets.US_ASCII),
            ByteArray(16).also { SecureRandom().nextBytes(it) }
        )
        // /O entry (algorithm 3.3, R>=3)
        var digest = md5(padPassword(ownerPw))
        repeat(50) { digest = md5(digest) }
        val ownerKey = digest.copyOf(16)
        var oValue = rc4(ownerKey, padPassword(userPw))
        for (i in 1..19) {
            oValue = rc4(ByteArray(16) { (ownerKey[it].toInt() xor i).toByte() }, oValue)
        }
        // file encryption key (algorithm 3.2, R>=3, 128-bit)
        val pBytes = byteArrayOf(
            (PERMISSIONS and 0xFF).toByte(),
            ((PERMISSIONS shr 8) and 0xFF).toByte(),
            ((PERMISSIONS shr 16) and 0xFF).toByte(),
            ((PERMISSIONS shr 24) and 0xFF).toByte()
        )
        var keyDigest = md5(padPassword(userPw), oValue, pBytes, fileId)
        repeat(50) { keyDigest = md5(keyDigest.copyOf(16)) }
        val fileKey = keyDigest.copyOf(16)
        // /U entry (algorithm 3.5, R>=3)
        var uValue = rc4(fileKey, md5(PADDING, fileId))
        for (i in 1..19) {
            uValue = rc4(ByteArray(16) { (fileKey[it].toInt() xor i).toByte() }, uValue)
        }
        uValue = uValue + ByteArray(16)
        return Encryption(oValue, uValue, fileKey, fileId)
    }

    private fun encryptObject(enc: Encryption, objNum: Int, data: ByteArray): ByteArray {
        val keyMaterial = md5(
            enc.fileKey,
            byteArrayOf(
                (objNum and 0xFF).toByte(),
                ((objNum shr 8) and 0xFF).toByte(),
                ((objNum shr 16) and 0xFF).toByte(),
                0, 0
            ),
            "sAlT".toByteArray(Charsets.US_ASCII)
        ).copyOf(16)
        val iv = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyMaterial, "AES"), IvParameterSpec(iv))
        return iv + cipher.doFinal(data)
    }

    // ---------------- writer ----------------

    private class PdfObject(val num: Int) {
        var dict: String = ""
        var stream: ByteArray? = null
        // hex strings inside dict that must be encrypted (info title etc.)
        var encryptDictStrings: Boolean = false
    }

    private fun hex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02X".format(it) }

    private fun fmt(v: Float): String =
        if (v == v.toInt().toFloat()) v.toInt().toString()
        else "%.2f".format(java.util.Locale.US, v)

    /**
     * Build the PDF. [password] empty = no encryption. [watermark] drawn
     * visibly, rotated, semi-transparent. Returns bytes written.
     */
    fun write(
        context: Context,
        pages: List<Page>,
        title: String,
        watermark: String,
        password: String,
        jpegQuality: Int,
        outFile: File
    ) {
        require(pages.isNotEmpty()) { "no pages" }
        val font = font(context)
        val enc = if (password.isNotEmpty()) computeEncryption(password) else null
        val fileId = enc?.fileId ?: md5(
            "AdvancedCamScan".toByteArray(Charsets.US_ASCII),
            title.toByteArray(Charsets.UTF_8),
            ByteArray(8).also { SecureRandom().nextBytes(it) }
        )

        // Collect used glyphs first (for ToUnicode + widths).
        val usedGlyphs = sortedMapOf<Int, Int>() // gid -> unicode
        fun glyphsFor(text: String): List<Int> {
            if (font == null) return emptyList()
            return visualOrder(text).map { c ->
                val gid = font.cmap[c.code] ?: 0
                if (gid != 0 && !usedGlyphs.containsKey(gid)) usedGlyphs[gid] = c.code
                gid
            }
        }
        val pageWordGlyphs: List<List<List<Int>>> =
            pages.map { page -> page.words.map { glyphsFor(it.text) } }
        val watermarkGlyphs = if (watermark.isNotBlank()) glyphsFor(watermark) else emptyList()

        val objects = ArrayList<PdfObject>()
        var nextNum = 1
        fun newObj(): PdfObject {
            val o = PdfObject(nextNum++)
            objects.add(o)
            return o
        }

        val catalog = newObj()
        val pagesObj = newObj()
        val fontObj = if (font != null) newObj() else null
        val cidFontObj = if (font != null) newObj() else null
        val descriptorObj = if (font != null) newObj() else null
        val fontFileObj = if (font != null) newObj() else null
        val toUnicodeObj = if (font != null) newObj() else null
        val gsObj = if (watermark.isNotBlank()) newObj() else null

        val pageObjs = ArrayList<PdfObject>()
        for ((index, page) in pages.withIndex()) {
            val bmp = page.bitmap
            val jpegOut = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(40, 98), jpegOut)
            val jpeg = jpegOut.toByteArray()

            val imageObj = newObj()
            imageObj.dict = "<< /Type /XObject /Subtype /Image /Width ${bmp.width} " +
                "/Height ${bmp.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 " +
                "/Filter /DCTDecode /Length ${jpeg.size} >>"
            imageObj.stream = jpeg

            val content = StringBuilder()
            val pw = page.pageWidthPt.toFloat()
            val ph = page.pageHeightPt.toFloat()
            val margin = page.marginPt
            val scale = min((pw - 2 * margin) / bmp.width, (ph - 2 * margin) / bmp.height)
            val dw = bmp.width * scale
            val dh = bmp.height * scale
            val left = (pw - dw) / 2f
            val bottom = (ph - dh) / 2f
            content.append("q ${fmt(dw)} 0 0 ${fmt(dh)} ${fmt(left)} ${fmt(bottom)} cm /Im0 Do Q\n")

            if (font != null) {
                // Invisible searchable text layer, words in reading order.
                for ((wi, word) in page.words.withIndex()) {
                    val glyphs = pageWordGlyphs[index][wi]
                    if (glyphs.isEmpty() || glyphs.all { it == 0 }) continue
                    val wx = left + word.x * dw
                    val wyTop = bottom + dh - word.y * dh
                    val ww = max(1f, word.w * dw)
                    val wh = max(4f, word.h * dh)
                    val fontSize = wh
                    val naturalWidth = glyphs.sumOf { g ->
                        if (g in font.widths.indices) font.widths[g] else font.unitsPerEm / 2
                    }.toFloat() / font.unitsPerEm * fontSize
                    val tz = (ww / max(1f, naturalWidth) * 100f).coerceIn(10f, 1000f)
                    val baseline = wyTop - wh * 0.82f
                    val hexText = glyphs.joinToString("") { "%04X".format(it) }
                    content.append(
                        "BT 3 Tr /F0 ${fmt(fontSize)} Tf ${fmt(tz)} Tz " +
                            "1 0 0 1 ${fmt(wx)} ${fmt(baseline)} Tm <$hexText> Tj ET\n"
                    )
                }
                if (watermark.isNotBlank() && watermarkGlyphs.isNotEmpty()) {
                    val fontSize = max(28f, pw / 14f)
                    val naturalWidth = watermarkGlyphs.sumOf { g ->
                        if (g in font.widths.indices) font.widths[g] else font.unitsPerEm / 2
                    }.toFloat() / font.unitsPerEm * fontSize
                    val hexText = watermarkGlyphs.joinToString("") { "%04X".format(it) }
                    val angle = -28.0 * Math.PI / 180.0
                    val cos = Math.cos(angle)
                    val sin = Math.sin(angle)
                    val cx = pw / 2f
                    val cy = ph / 2f
                    val tx = cx - (naturalWidth / 2f * cos).toFloat()
                    val ty = cy - (naturalWidth / 2f * sin).toFloat()
                    content.append(
                        "q /GS0 gs 0.08 0.35 0.30 rg BT 0 Tr /F0 ${fmt(fontSize)} Tf " +
                            "${fmt(cos.toFloat())} ${fmt(sin.toFloat())} ${fmt((-sin).toFloat())} " +
                            "${fmt(cos.toFloat())} ${fmt(tx)} ${fmt(ty)} Tm <$hexText> Tj ET Q\n"
                    )
                }
            }

            val contentBytes = content.toString().toByteArray(Charsets.US_ASCII)
            val contentObj = newObj()
            contentObj.dict = "<< /Length ${contentBytes.size} >>"
            contentObj.stream = contentBytes

            val pageObj = newObj()
            val resources = StringBuilder("<< /XObject << /Im0 ${imageObj.num} 0 R >>")
            if (fontObj != null) resources.append(" /Font << /F0 ${fontObj.num} 0 R >>")
            if (gsObj != null) resources.append(" /ExtGState << /GS0 ${gsObj.num} 0 R >>")
            resources.append(" >>")
            pageObj.dict = "<< /Type /Page /Parent ${pagesObj.num} 0 R " +
                "/MediaBox [0 0 ${page.pageWidthPt} ${page.pageHeightPt}] " +
                "/Resources $resources /Contents ${contentObj.num} 0 R >>"
            pageObjs.add(pageObj)
        }

        catalog.dict = "<< /Type /Catalog /Pages ${pagesObj.num} 0 R >>"
        pagesObj.dict = "<< /Type /Pages /Kids [" +
            pageObjs.joinToString(" ") { "${it.num} 0 R" } +
            "] /Count ${pageObjs.size} >>"

        if (font != null && fontObj != null && cidFontObj != null &&
            descriptorObj != null && fontFileObj != null && toUnicodeObj != null
        ) {
            fontObj.dict = "<< /Type /Font /Subtype /Type0 /BaseFont /Tajawal-Regular " +
                "/Encoding /Identity-H /DescendantFonts [${cidFontObj.num} 0 R] " +
                "/ToUnicode ${toUnicodeObj.num} 0 R >>"
            val scaleW = 1000f / font.unitsPerEm
            val wArray = usedGlyphs.keys.joinToString(" ") { gid ->
                val w = if (gid in font.widths.indices) (font.widths[gid] * scaleW).toInt() else 500
                "$gid [$w]"
            }
            cidFontObj.dict = "<< /Type /Font /Subtype /CIDFontType2 " +
                "/BaseFont /Tajawal-Regular /CIDSystemInfo " +
                "<< /Registry (Adobe) /Ordering (Identity) /Supplement 0 >> " +
                "/FontDescriptor ${descriptorObj.num} 0 R /DW 500 /W [$wArray] " +
                "/CIDToGIDMap /Identity >>"
            descriptorObj.dict = "<< /Type /FontDescriptor /FontName /Tajawal-Regular " +
                "/Flags 4 /FontBBox [0 ${(font.descent * scaleW).toInt()} 1000 " +
                "${(font.ascent * scaleW).toInt()}] /Ascent ${(font.ascent * scaleW).toInt()} " +
                "/Descent ${(font.descent * scaleW).toInt()} " +
                "/CapHeight ${(font.ascent * scaleW).toInt()} /StemV 80 " +
                "/FontFile2 ${fontFileObj.num} 0 R >>"
            fontFileObj.dict = "<< /Length ${font.bytes.size} /Length1 ${font.bytes.size} >>"
            fontFileObj.stream = font.bytes

            val tu = StringBuilder()
            tu.append("/CIDInit /ProcSet findresource begin\n12 dict begin\nbegincmap\n")
            tu.append("/CIDSystemInfo << /Registry (Adobe) /Ordering (UCS) /Supplement 0 >> def\n")
            tu.append("/CMapName /Adobe-Identity-UCS def\n/CMapType 2 def\n")
            tu.append("1 begincodespacerange\n<0000> <FFFF>\nendcodespacerange\n")
            val entries = usedGlyphs.entries.toList()
            var i = 0
            while (i < entries.size) {
                val chunk = entries.subList(i, min(i + 100, entries.size))
                tu.append("${chunk.size} beginbfchar\n")
                for ((gid, cp) in chunk) {
                    tu.append("<%04X> <%04X>\n".format(gid, cp))
                }
                tu.append("endbfchar\n")
                i += 100
            }
            tu.append("endcmap\nCMapName currentdict /CMap defineresource pop\nend\nend\n")
            val tuBytes = tu.toString().toByteArray(Charsets.US_ASCII)
            toUnicodeObj.dict = "<< /Length ${tuBytes.size} >>"
            toUnicodeObj.stream = tuBytes
        }
        gsObj?.dict = "<< /Type /ExtGState /ca 0.22 /CA 0.22 >>"

        val infoObj = newObj()
        val titleUtf16 = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            title.toByteArray(Charsets.UTF_16BE)
        infoObj.dict = "<< /Title <${hex(titleUtf16)}> " +
            "/Creator <${hex("Advanced Cam Scan".toByteArray(Charsets.US_ASCII))}> " +
            "/Producer <${hex("Advanced Cam Scan - IBHAMADA".toByteArray(Charsets.US_ASCII))}> >>"
        infoObj.encryptDictStrings = true

        var encryptObj: PdfObject? = null
        if (enc != null) {
            encryptObj = newObj()
            encryptObj.dict = "<< /Filter /Standard /V 4 /R 4 /Length 128 " +
                "/CF << /StdCF << /CFM /AESV2 /AuthEvent /DocOpen /Length 16 >> >> " +
                "/StmF /StdCF /StrF /StdCF /O <${hex(enc.oValue)}> " +
                "/U <${hex(enc.uValue)}> /P $PERMISSIONS >>"
        }

        // Serialize with xref table.
        val out = ByteArrayOutputStream()
        out.write("%PDF-1.6\n%".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte()))
        out.write("\n".toByteArray(Charsets.US_ASCII))
        val offsets = HashMap<Int, Int>()
        for (obj in objects) {
            offsets[obj.num] = out.size()
            out.write("${obj.num} 0 obj\n".toByteArray(Charsets.US_ASCII))
            var dict = obj.dict
            var stream = obj.stream
            if (enc != null && obj !== encryptObj) {
                if (stream != null) {
                    val encrypted = encryptObject(enc, obj.num, stream)
                    dict = dict.replace(
                        Regex("/Length \\d+"),
                        "/Length ${encrypted.size}"
                    )
                    stream = encrypted
                }
                if (obj.encryptDictStrings) {
                    dict = Regex("<([0-9A-Fa-f]+)>").replace(dict) { m ->
                        val raw = m.groupValues[1].chunked(2)
                            .map { it.toInt(16).toByte() }.toByteArray()
                        "<" + hex(encryptObject(enc, obj.num, raw)) + ">"
                    }
                }
            }
            out.write(dict.toByteArray(Charsets.US_ASCII))
            if (stream != null) {
                out.write("\nstream\n".toByteArray(Charsets.US_ASCII))
                out.write(stream)
                out.write("\nendstream".toByteArray(Charsets.US_ASCII))
            }
            out.write("\nendobj\n".toByteArray(Charsets.US_ASCII))
        }
        val xrefPos = out.size()
        val size = nextNum
        val trailer = StringBuilder()
        trailer.append("xref\n0 $size\n")
        trailer.append("0000000000 65535 f \n")
        for (n in 1 until size) {
            trailer.append("%010d 00000 n \n".format(offsets[n] ?: 0))
        }
        trailer.append("trailer\n<< /Size $size /Root ${catalog.num} 0 R ")
        trailer.append("/Info ${infoObj.num} 0 R ")
        trailer.append("/ID [<${hex(fileId)}> <${hex(fileId)}>] ")
        if (encryptObj != null) trailer.append("/Encrypt ${encryptObj.num} 0 R ")
        trailer.append(">>\nstartxref\n$xrefPos\n%%EOF\n")
        out.write(trailer.toString().toByteArray(Charsets.US_ASCII))
        outFile.parentFile?.mkdirs()
        outFile.writeBytes(out.toByteArray())
    }
}
