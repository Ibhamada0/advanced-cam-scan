package com.scanmaster

import java.util.Calendar
import kotlin.math.abs

/**
 * ICAO Doc 9303 machine-readable zone (MRZ) parser for TD1 (3x30, ID cards),
 * TD2 (2x36) and TD3 (2x44, passports). Pure Kotlin, no Android and no new
 * model: it consumes text from the existing PP-OCRv5 engine.
 *
 * Robustness for OCR input:
 *  - candidate MRZ lines are located inside a larger OCR page dump;
 *  - common OCR confusions are corrected contextually (O->0 in date/check
 *    positions, 0->O in country/name positions, bracket-like glyphs -> '<');
 *  - if check digits still fail, a bounded search over confusion-set
 *    substitutions (never rewriting a check digit itself) looks for the
 *    smallest correction that makes every check digit pass. Every applied
 *    correction is reported, so the UI can show what was changed.
 *
 * Check digit: character values 0-9 as-is, A-Z = 10-35, '<' = 0, weighted
 * 7-3-1 repeating, sum mod 10 (ICAO 9303 Part 3).
 */
object MrzParser {

    data class Check(val name: String, val expected: Int, val actual: String, val ok: Boolean)

    data class Result(
        val found: Boolean,
        val format: String,
        val documentType: String,
        val issuingCountry: String,
        val surname: String,
        val givenNames: String,
        val documentNumber: String,
        val nationality: String,
        val dateOfBirth: String,
        val dateOfBirthIso: String,
        val sex: String,
        val expiryDate: String,
        val expiryDateIso: String,
        val optionalData: String,
        val valid: Boolean,
        val checks: List<Check>,
        val rawLines: List<String>,
        val correctedLines: List<String>,
        val corrections: List<String>,
        val score: Int
    )

    private fun emptyResult() = Result(
        false, "", "", "", "", "", "", "", "", "", "", "", "", "",
        false, emptyList(), emptyList(), emptyList(), emptyList(), 0
    )

    /** ICAO 9303 check digit for [s]. */
    fun checkDigit(s: String): Int {
        var sum = 0
        val weights = intArrayOf(7, 3, 1)
        for ((i, c) in s.withIndex()) {
            val v = when {
                c in '0'..'9' -> c - '0'
                c in 'A'..'Z' -> c - 'A' + 10
                else -> 0 // '<' filler
            }
            sum += v * weights[i % 3]
        }
        return sum % 10
    }

    fun parse(text: String): Result {
        return try {
            parseInternal(text)
        } catch (t: Throwable) {
            emptyResult()
        }
    }

    // ---------- candidate extraction ----------

    private fun normalizeRawLine(line: String): String {
        val sb = StringBuilder()
        for (raw in line.uppercase()) {
            when (raw) {
                ' ', '\t', '\r', '\n' -> Unit
                '<', '«', '(', '{', '[', '‹', '≤' -> sb.append('<')
                '>' -> sb.append('<') // OCR often flips the filler chevron
                in 'A'..'Z', in '0'..'9' -> sb.append(raw)
                '|' -> sb.append('I')
                else -> Unit // drop punctuation / Arabic / noise glyphs
            }
        }
        return sb.toString()
    }

    private data class Candidate(val format: String, val lines: List<String>, val raw: List<String>)

    private fun candidatesFrom(text: String): List<Candidate> {
        val rawLines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val norm = rawLines.map { normalizeRawLine(it) }
        val out = ArrayList<Candidate>()
        // A whole MRZ OCR'd as one glued line.
        for ((i, line) in norm.withIndex()) {
            when (line.length) {
                88 -> out.add(Candidate("TD3", listOf(line.substring(0, 44), line.substring(44)), listOf(rawLines[i])))
                72 -> out.add(Candidate("TD2", listOf(line.substring(0, 36), line.substring(36)), listOf(rawLines[i])))
                90 -> out.add(
                    Candidate(
                        "TD1",
                        listOf(line.substring(0, 30), line.substring(30, 60), line.substring(60)),
                        listOf(rawLines[i])
                    )
                )
            }
        }
        val specs = listOf(Triple("TD3", 2, 44), Triple("TD2", 2, 36), Triple("TD1", 3, 30))
        for ((format, count, len) in specs) {
            for (start in 0..norm.size - count) {
                val window = norm.subList(start, start + count)
                // Each line must be close to the format length and look MRZ-like
                // (fillers present, or mostly alnum with a long run).
                val plausible = window.all { abs(it.length - len) <= 3 && it.length >= len - 3 } &&
                    window.any { it.count { ch -> ch == '<' } >= 2 }
                if (plausible) {
                    out.add(Candidate(format, window.toList(), rawLines.subList(start, start + count).toList()))
                }
            }
        }
        return out
    }

    /** Force a line to [len] by padding/truncating, preferring filler runs. */
    private fun fitLength(line: String, len: Int, corrections: MutableList<String>): String {
        if (line.length == len) return line
        if (line.length < len) {
            val missing = len - line.length
            // Insert fillers into the longest existing filler run if any,
            // otherwise pad at the end (name/optional fields live there).
            var bestStart = -1
            var bestRun = 0
            var i = 0
            while (i < line.length) {
                if (line[i] == '<') {
                    var j = i
                    while (j < line.length && line[j] == '<') j++
                    if (j - i > bestRun) { bestRun = j - i; bestStart = i }
                    i = j
                } else i++
            }
            corrections.add("length: padded $missing filler(s)")
            return if (bestStart >= 0 && bestRun >= 2) {
                line.substring(0, bestStart) + "<".repeat(missing) + line.substring(bestStart)
            } else {
                line + "<".repeat(missing)
            }
        }
        val extra = line.length - len
        // Remove fillers from the longest filler run first.
        var bestStart = -1
        var bestRun = 0
        var i = 0
        while (i < line.length) {
            if (line[i] == '<') {
                var j = i
                while (j < line.length && line[j] == '<') j++
                if (j - i > bestRun) { bestRun = j - i; bestStart = i }
                i = j
            } else i++
        }
        corrections.add("length: removed $extra extra character(s)")
        return if (bestStart >= 0 && bestRun > extra) {
            line.substring(0, bestStart) + line.substring(bestStart + extra)
        } else {
            line.substring(0, len)
        }
    }

    // ---------- field layout ----------

    private enum class Kind { ALPHA, DIGIT, SEX, ALNUM, NAME }

    /** Per-line position kinds for contextual OCR correction. */
    private fun kindsFor(format: String): List<List<Kind>> {
        fun kinds(len: Int, vararg ranges: Pair<IntRange, Kind>): List<Kind> {
            val arr = MutableList(len) { Kind.ALNUM }
            for ((range, kind) in ranges) for (i in range) if (i in 0 until len) arr[i] = kind
            return arr
        }
        return when (format) {
            "TD3" -> listOf(
                kinds(44, 0..1 to Kind.ALPHA, 2..4 to Kind.ALPHA, 5..43 to Kind.NAME),
                kinds(
                    44,
                    9..9 to Kind.DIGIT, 10..12 to Kind.ALPHA, 13..19 to Kind.DIGIT,
                    20..20 to Kind.SEX, 21..27 to Kind.DIGIT, 42..43 to Kind.DIGIT
                )
            )
            "TD2" -> listOf(
                kinds(36, 0..1 to Kind.ALPHA, 2..4 to Kind.ALPHA, 5..35 to Kind.NAME),
                kinds(
                    36,
                    9..9 to Kind.DIGIT, 10..12 to Kind.ALPHA, 13..19 to Kind.DIGIT,
                    20..20 to Kind.SEX, 21..27 to Kind.DIGIT, 35..35 to Kind.DIGIT
                )
            )
            else -> listOf( // TD1
                kinds(30, 0..1 to Kind.ALPHA, 2..4 to Kind.ALPHA, 14..14 to Kind.DIGIT),
                kinds(
                    30,
                    0..6 to Kind.DIGIT, 7..7 to Kind.SEX, 8..14 to Kind.DIGIT,
                    15..17 to Kind.ALPHA, 29..29 to Kind.DIGIT
                ),
                kinds(30, 0..29 to Kind.NAME)
            )
        }
    }

    private val digitFix = mapOf(
        'O' to '0', 'Q' to '0', 'D' to '0', 'I' to '1', 'L' to '1',
        'Z' to '2', 'S' to '5', 'B' to '8', 'G' to '6', 'T' to '7', 'A' to '4'
    )
    private val alphaFix = mapOf(
        '0' to 'O', '1' to 'I', '5' to 'S', '8' to 'B', '2' to 'Z', '6' to 'G', '4' to 'A'
    )

    private fun contextualFix(
        format: String, lines: List<String>, corrections: MutableList<String>
    ): List<String> {
        val kinds = kindsFor(format)
        return lines.mapIndexed { li, line ->
            val chars = line.toCharArray()
            for (i in chars.indices) {
                val c = chars[i]
                val fixed: Char? = when (kinds[li][i]) {
                    Kind.DIGIT -> if (c.isDigit() || c == '<') null else digitFix[c]
                    Kind.ALPHA, Kind.NAME -> if (c.isLetter() || c == '<') null else alphaFix[c]
                    Kind.SEX -> when (c) {
                        'M', 'F', 'X', '<' -> null
                        'H', 'N' -> 'M'
                        'E', 'P' -> 'F'
                        else -> '<'
                    }
                    Kind.ALNUM -> null
                }
                if (fixed != null && fixed != c) {
                    corrections.add("line${li + 1}[${i + 1}]: $c->$fixed")
                    chars[i] = fixed
                }
            }
            String(chars)
        }
    }

    // ---------- checks ----------

    private data class CheckSpec(val name: String, val data: String, val actual: String)

    private fun checkSpecs(format: String, l: List<String>): List<CheckSpec> {
        return when (format) {
            "TD3" -> listOf(
                CheckSpec("documentNumber", l[1].substring(0, 9), l[1].substring(9, 10)),
                CheckSpec("dateOfBirth", l[1].substring(13, 19), l[1].substring(19, 20)),
                CheckSpec("expiryDate", l[1].substring(21, 27), l[1].substring(27, 28)),
                CheckSpec("optionalData", l[1].substring(28, 42), l[1].substring(42, 43)),
                CheckSpec(
                    "composite",
                    l[1].substring(0, 10) + l[1].substring(13, 20) + l[1].substring(21, 43),
                    l[1].substring(43, 44)
                )
            )
            "TD2" -> listOf(
                CheckSpec("documentNumber", l[1].substring(0, 9), l[1].substring(9, 10)),
                CheckSpec("dateOfBirth", l[1].substring(13, 19), l[1].substring(19, 20)),
                CheckSpec("expiryDate", l[1].substring(21, 27), l[1].substring(27, 28)),
                CheckSpec(
                    "composite",
                    l[1].substring(0, 10) + l[1].substring(13, 20) + l[1].substring(21, 35),
                    l[1].substring(35, 36)
                )
            )
            else -> listOf( // TD1
                CheckSpec("documentNumber", l[0].substring(5, 14), l[0].substring(14, 15)),
                CheckSpec("dateOfBirth", l[1].substring(0, 6), l[1].substring(6, 7)),
                CheckSpec("expiryDate", l[1].substring(8, 14), l[1].substring(14, 15)),
                CheckSpec(
                    "composite",
                    l[0].substring(5, 30) + l[1].substring(0, 7) +
                        l[1].substring(8, 15) + l[1].substring(18, 29),
                    l[1].substring(29, 30)
                )
            )
        }
    }

    private fun evaluateChecks(format: String, lines: List<String>): List<Check> {
        return checkSpecs(format, lines).map { spec ->
            val expected = checkDigit(spec.data)
            // An empty optional/personal field may carry '<' or '0' as its
            // check character (issuer-dependent); accept both.
            val emptyOptional = spec.name == "optionalData" && spec.data.all { it == '<' }
            val ok = spec.actual == expected.toString() ||
                (emptyOptional && (spec.actual == "<" || spec.actual == "0"))
            Check(spec.name, expected, spec.actual, ok)
        }
    }

    // Confusion alternatives for check-guided correction (both directions).
    private val confusion: Map<Char, List<Char>> = mapOf(
        '0' to listOf('O', 'Q', '8'), 'O' to listOf('0', 'Q'), 'Q' to listOf('0', 'O'),
        '1' to listOf('I', 'L', '7'), 'I' to listOf('1', 'L'), 'L' to listOf('1', 'I'),
        '2' to listOf('Z'), 'Z' to listOf('2'),
        '5' to listOf('S', '6'), 'S' to listOf('5'),
        '8' to listOf('B', '0', '6'), 'B' to listOf('8'),
        '6' to listOf('G', '5', '8'), 'G' to listOf('6', 'C'),
        '7' to listOf('T', '1'), 'T' to listOf('7'),
        '4' to listOf('A', '9'), 'A' to listOf('4'),
        '9' to listOf('4', 'G'), '3' to listOf('8'),
        'C' to listOf('<', 'G', 'O'), 'K' to listOf('<'),
        '<' to listOf('C'), 'D' to listOf('0', 'O'), 'E' to listOf('F'),
        'F' to listOf('E'), 'M' to listOf('H', 'N'), 'H' to listOf('M'),
        'U' to listOf('V'), 'V' to listOf('U'), 'Y' to listOf('V')
    )

    /** Positions that feed a check digit (never the check positions). */
    private fun coveredPositions(format: String): Set<Pair<Int, Int>> {
        val pos = HashSet<Pair<Int, Int>>()
        fun add(line: Int, range: IntRange) { for (i in range) pos.add(line to i) }
        when (format) {
            "TD3" -> { add(1, 0..8); add(1, 13..18); add(1, 21..26); add(1, 28..41) }
            "TD2" -> { add(1, 0..8); add(1, 13..18); add(1, 21..26); add(1, 28..34) }
            else -> { add(0, 5..29); add(1, 0..5); add(1, 8..13); add(1, 18..28) }
        }
        return pos
    }

    private fun datesPlausible(format: String, l: List<String>): Boolean {
        val dob: String
        val expiry: String
        when (format) {
            "TD3", "TD2" -> { dob = l[1].substring(13, 19); expiry = l[1].substring(21, 27) }
            else -> { dob = l[1].substring(0, 6); expiry = l[1].substring(8, 14) }
        }
        return validYymmdd(dob) && validYymmdd(expiry)
    }

    private fun validYymmdd(s: String): Boolean {
        if (s.length != 6 || !s.all { it.isDigit() }) return false
        val month = s.substring(2, 4).toInt()
        val day = s.substring(4, 6).toInt()
        if (month !in 1..12 || day !in 1..31) return false
        if (month == 2 && day > 29) return false
        if (month in intArrayOf(4, 6, 9, 11) && day > 30) return false
        return true
    }

    /**
     * Bounded search: smallest number of confusion substitutions (1, then 2)
     * that makes every check digit pass with plausible dates. Returns the
     * corrected lines + descriptions, or null when nothing within budget works.
     */
    private fun guidedCorrection(
        format: String, lines: List<String>
    ): Pair<List<String>, List<String>>? {
        val covered = coveredPositions(format)
        data class Sub(val line: Int, val idx: Int, val from: Char, val to: Char)
        val options = ArrayList<Sub>()
        for ((li, idx) in covered.sortedWith(compareBy({ it.first }, { it.second }))) {
            val c = lines[li][idx]
            for (alt in confusion[c].orEmpty()) options.add(Sub(li, idx, c, alt))
        }
        fun apply(subs: List<Sub>): List<String> {
            val copy = lines.map { it.toCharArray() }
            for (s in subs) copy[s.line][s.idx] = s.to
            return copy.map { String(it) }
        }
        fun accept(candidate: List<String>): Boolean {
            // Re-apply contextual rules so a fix cannot leave letters in
            // digit positions etc.
            val scratch = ArrayList<String>()
            val fixed = contextualFix(format, candidate, scratch)
            return fixed == candidate &&
                evaluateChecks(format, candidate).all { it.ok } &&
                datesPlausible(format, candidate)
        }
        // Collect every solution within budget and rank them: check digits
        // are only mod-10, so several different corrections can satisfy
        // them. Prefer fewer substitutions, letter<->digit confusion fixes
        // (O->0, B->8) over digit->digit rewrites, and results with fewer
        // stray letters inside the document-number / optional fields.
        data class Solution(val lines: List<String>, val subs: List<Sub>, val cost: Int)
        val solutions = ArrayList<Solution>()
        fun consider(subs: List<Sub>) {
            val candidate = apply(subs)
            if (!accept(candidate)) return
            val classChanges = subs.count { it.from.isLetter() != it.to.isLetter() }
            val docField = when (format) {
                "TD1" -> candidate[0].substring(5, 14) + candidate[0].substring(15, 30)
                else -> candidate[1].substring(0, 9) +
                    candidate[1].substring(28, if (format == "TD3") 42 else 35)
            }
            val strayLetters = docField.count { it.isLetter() }
            val cost = subs.size * 10 - classChanges * 4 + strayLetters * 3
            solutions.add(Solution(candidate, subs, cost))
        }
        for (sub in options) consider(listOf(sub))
        val capped = options.take(160)
        for (a in capped.indices) {
            for (b in a + 1 until capped.size) {
                val s1 = capped[a]
                val s2 = capped[b]
                if (s1.line == s2.line && s1.idx == s2.idx) continue
                consider(listOf(s1, s2))
                if (solutions.size >= 40) break
            }
            if (solutions.size >= 40) break
        }
        val best = solutions.minByOrNull { it.cost } ?: return null
        return best.lines to best.subs.map {
            "check-guided line${it.line + 1}[${it.idx + 1}]: ${it.from}->${it.to}"
        }
    }

    // ---------- field extraction ----------

    private fun cleanField(s: String): String = s.trim('<', ' ')

    private fun parseName(nameField: String): Pair<String, String> {
        val parts = nameField.split("<<", limit = 2)
        val surname = parts[0].replace('<', ' ').trim().replace(Regex("\\s+"), " ")
        val given = if (parts.size > 1) {
            parts[1].replace('<', ' ').trim().replace(Regex("\\s+"), " ")
        } else ""
        return surname to given
    }

    private fun isoDate(yymmdd: String, isBirth: Boolean): String {
        if (!validYymmdd(yymmdd)) return ""
        val yy = yymmdd.substring(0, 2).toInt()
        val currentYy = Calendar.getInstance().get(Calendar.YEAR) % 100
        val year = if (isBirth) {
            if (yy <= currentYy) 2000 + yy else 1900 + yy
        } else {
            if (yy < 70) 2000 + yy else 1900 + yy
        }
        return "%04d-%s-%s".format(year, yymmdd.substring(2, 4), yymmdd.substring(4, 6))
    }

    private fun buildResult(
        format: String, lines: List<String>, raw: List<String>, corrections: List<String>
    ): Result {
        val checks = evaluateChecks(format, lines)
        val valid = checks.all { it.ok } && datesPlausible(format, lines)
        val type: String
        val issuer: String
        val nameField: String
        val docNumber: String
        val nationality: String
        val dob: String
        val sex: String
        val expiry: String
        val optional: String
        when (format) {
            "TD3" -> {
                type = lines[0].substring(0, 2); issuer = lines[0].substring(2, 5)
                nameField = lines[0].substring(5)
                docNumber = lines[1].substring(0, 9); nationality = lines[1].substring(10, 13)
                dob = lines[1].substring(13, 19); sex = lines[1].substring(20, 21)
                expiry = lines[1].substring(21, 27); optional = lines[1].substring(28, 42)
            }
            "TD2" -> {
                type = lines[0].substring(0, 2); issuer = lines[0].substring(2, 5)
                nameField = lines[0].substring(5)
                docNumber = lines[1].substring(0, 9); nationality = lines[1].substring(10, 13)
                dob = lines[1].substring(13, 19); sex = lines[1].substring(20, 21)
                expiry = lines[1].substring(21, 27); optional = lines[1].substring(28, 35)
            }
            else -> { // TD1
                type = lines[0].substring(0, 2); issuer = lines[0].substring(2, 5)
                docNumber = lines[0].substring(5, 14)
                val optional1 = lines[0].substring(15, 30)
                dob = lines[1].substring(0, 6); sex = lines[1].substring(7, 8)
                expiry = lines[1].substring(8, 14); nationality = lines[1].substring(15, 18)
                val optional2 = lines[1].substring(18, 29)
                optional = listOf(cleanField(optional1), cleanField(optional2))
                    .filter { it.isNotEmpty() }.joinToString(" ")
                nameField = lines[2]
            }
        }
        val (surname, given) = parseName(nameField)
        val passed = checks.count { it.ok }
        var score = passed * 20
        if (valid) score += 40
        if (nameField.contains("<<")) score += 10
        if (type.firstOrNull() in listOf('P', 'I', 'A', 'C', 'V')) score += 10
        if (datesPlausible(format, lines)) score += 10
        score -= corrections.size * 2
        val found = passed >= (checks.size + 1) / 2 || valid
        return Result(
            found = found,
            format = format,
            documentType = cleanField(type),
            issuingCountry = cleanField(issuer),
            surname = surname,
            givenNames = given,
            documentNumber = cleanField(docNumber),
            nationality = cleanField(nationality),
            dateOfBirth = dob,
            dateOfBirthIso = isoDate(dob, isBirth = true),
            sex = if (sex == "<") "" else sex,
            expiryDate = expiry,
            expiryDateIso = isoDate(expiry, isBirth = false),
            optionalData = if (format == "TD1") optional else cleanField(optional),
            valid = valid,
            checks = checks,
            rawLines = raw,
            correctedLines = lines,
            corrections = corrections,
            score = score
        )
    }

    private fun parseInternal(text: String): Result {
        val candidates = candidatesFrom(text)
        if (candidates.isEmpty()) return emptyResult()
        var best: Result? = null
        for (cand in candidates) {
            val len = when (cand.format) { "TD3" -> 44; "TD2" -> 36; else -> 30 }
            val corrections = ArrayList<String>()
            var lines = cand.lines.map { fitLength(it, len, corrections) }
            lines = contextualFix(cand.format, lines, corrections)
            if (!evaluateChecks(cand.format, lines).all { it.ok }) {
                val guided = guidedCorrection(cand.format, lines)
                if (guided != null) {
                    lines = guided.first
                    corrections.addAll(guided.second)
                }
            }
            val result = buildResult(cand.format, lines, cand.raw, corrections)
            if (best == null || result.score > best.score) best = result
            if (result.valid && result.corrections.isEmpty()) break
        }
        return best ?: emptyResult()
    }

    // ---------- JSON (manual, no Android dependency) ----------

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

    fun toJson(r: Result): String {
        val sb = StringBuilder()
        sb.append("{")
        sb.append("\"found\":").append(r.found)
        sb.append(",\"format\":\"").append(esc(r.format)).append('"')
        sb.append(",\"documentType\":\"").append(esc(r.documentType)).append('"')
        sb.append(",\"issuingCountry\":\"").append(esc(r.issuingCountry)).append('"')
        sb.append(",\"surname\":\"").append(esc(r.surname)).append('"')
        sb.append(",\"givenNames\":\"").append(esc(r.givenNames)).append('"')
        sb.append(",\"documentNumber\":\"").append(esc(r.documentNumber)).append('"')
        sb.append(",\"nationality\":\"").append(esc(r.nationality)).append('"')
        sb.append(",\"dateOfBirth\":\"").append(esc(r.dateOfBirth)).append('"')
        sb.append(",\"dateOfBirthIso\":\"").append(esc(r.dateOfBirthIso)).append('"')
        sb.append(",\"sex\":\"").append(esc(r.sex)).append('"')
        sb.append(",\"expiryDate\":\"").append(esc(r.expiryDate)).append('"')
        sb.append(",\"expiryDateIso\":\"").append(esc(r.expiryDateIso)).append('"')
        sb.append(",\"optionalData\":\"").append(esc(r.optionalData)).append('"')
        sb.append(",\"valid\":").append(r.valid)
        sb.append(",\"score\":").append(r.score)
        sb.append(",\"checks\":[")
        sb.append(r.checks.joinToString(",") { c ->
            "{\"name\":\"${esc(c.name)}\",\"expected\":${c.expected}," +
                "\"actual\":\"${esc(c.actual)}\",\"ok\":${c.ok}}"
        })
        sb.append("]")
        fun strArray(name: String, values: List<String>) {
            sb.append(",\"").append(name).append("\":[")
            sb.append(values.joinToString(",") { "\"${esc(it)}\"" })
            sb.append("]")
        }
        strArray("rawLines", r.rawLines)
        strArray("correctedLines", r.correctedLines)
        strArray("corrections", r.corrections)
        sb.append("}")
        return sb.toString()
    }
}
