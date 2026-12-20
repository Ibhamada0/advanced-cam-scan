package com.scanmaster

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Smart document quad detector (pure Kotlin, no OpenCV native weight).
 *
 * Why the old detector felt "dumb": it collected every Sobel edge pixel —
 * text strokes, shadows, desk texture — took their convex hull and used the
 * hull extremes as corners. Any stray edge outside the page stretched the
 * quad, and interior text shrank it; there was no validation at all.
 *
 * This engine instead generates many candidate quads from independent
 * strategies and scores each one, keeping only the best:
 *  1. Canny-style edges (Gaussian blur, Sobel, non-maximum suppression,
 *     hysteresis thresholds from magnitude percentiles) -> edge components.
 *  2. Otsu threshold, both polarities (bright page on dark desk and back).
 *  3. Adaptive (local-mean) threshold, both polarities — survives shadows
 *     and uneven lighting.
 *  4. Low-saturation bright mask — white paper on a coloured desk.
 * Each mask is cleaned (morphological close/open), split into connected
 * components, and every large component contributes candidates via convex
 * hull + Douglas-Peucker polygon approximation at several epsilons, hull
 * extremes, and minimum-area rectangles (rotating calipers).
 *
 * Candidates are scored on geometry (area, angles, opposite-side ratios,
 * aspect), edge support along the perimeter, and inside/outside contrast.
 * The winner's sides are refined by total-least-squares line fits to nearby
 * strong edge pixels, then intersected. Below the confidence threshold the
 * detector reports "not detected" with a full-frame quad instead of
 * returning a wrong crop that would ruin the page.
 */
object DocumentDetector {

    data class Result(val quad: FloatArray, val detected: Boolean, val confidence: Float)

    private val FULL_FRAME = floatArrayOf(0.02f, 0.02f, 0.98f, 0.02f, 0.98f, 0.98f, 0.02f, 0.98f)
    private const val CONFIDENCE_THRESHOLD = 0.50f

    /** Final capture/import detection (strongest-model cascade). */
    fun detect(bitmap: Bitmap): Result {
        try { AiDocumentDetector.detectFinal(bitmap)?.let { return it } }
        catch (t: Throwable) { /* AI failure must never crash; classical below */ }
        return detectClassical(bitmap, 640, null)
    }

    /**
     * [maxDim] caps the working resolution (live analysis passes ~440 for
     * speed; still capture keeps 640). [priorQuad] is the normalized quad
     * tracked in the previous frame: candidates near it get a scoring bonus
     * so the outline stays glued to the same page over patterned desks and
     * keyboards instead of hopping to a neighbouring rectangle.
     */
    /** Live-outline detection (mode's live model, see AiDocumentDetector). */
    fun detect(bitmap: Bitmap, maxDim: Int, priorQuad: FloatArray?): Result {
        try { AiDocumentDetector.detectLive(bitmap)?.let { return it } }
        catch (t: Throwable) { /* AI failure must never crash; classical below */ }
        return detectClassical(bitmap, maxDim, priorQuad)
    }

    private fun detectClassical(bitmap: Bitmap, maxDim: Int, priorQuad: FloatArray?): Result {
        val scale = maxDim.toFloat() / max(bitmap.width, bitmap.height)
        val bmp = if (scale < 1f) Bitmap.createScaledBitmap(
            bitmap,
            max(8, (bitmap.width * scale).toInt()),
            max(8, (bitmap.height * scale).toInt()), true
        ) else bitmap
        val w = bmp.width; val h = bmp.height
        if (w < 40 || h < 40) return Result(FULL_FRAME.copyOf(), false, 0f)
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        if (bmp !== bitmap) bmp.recycle()
        return detectPixels(px, w, h, priorQuad)
    }

    /** Core detector on raw ARGB pixels; kept Android-free for testability. */
    fun detectPixels(px: IntArray, w: Int, h: Int, priorQuad: FloatArray? = null): Result {
        val n = w * h
        val gray = FloatArray(n)
        val sat = FloatArray(n)
        for (i in 0 until n) {
            val c = px[i]
            val r = Color.red(c); val g = Color.green(c); val b = Color.blue(c)
            gray[i] = 0.299f * r + 0.587f * g + 0.114f * b
            sat[i] = (max(r, max(g, b)) - min(r, min(g, b))).toFloat()
        }
        val blur = gaussianBlur(gray, w, h)

        // ---- Sobel gradients + non-maximum suppression (Canny core) ----
        val gx = FloatArray(n); val gy = FloatArray(n); val mag = FloatArray(n)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val vx = -blur[i - w - 1] - 2 * blur[i - 1] - blur[i + w - 1] +
                blur[i - w + 1] + 2 * blur[i + 1] + blur[i + w + 1]
            val vy = -blur[i - w - 1] - 2 * blur[i - w] - blur[i - w + 1] +
                blur[i + w - 1] + 2 * blur[i + w] + blur[i + w + 1]
            gx[i] = vx; gy[i] = vy; mag[i] = hypot(vx, vy)
        }
        val nms = FloatArray(n)
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val m = mag[i]
            if (m <= 0f) continue
            val angle = (Math.toDegrees(atan2(gy[i].toDouble(), gx[i].toDouble())) + 180) % 180
            val (a, b) = when {
                angle < 22.5 || angle >= 157.5 -> mag[i - 1] to mag[i + 1]
                angle < 67.5 -> mag[i - w + 1] to mag[i + w - 1]
                angle < 112.5 -> mag[i - w] to mag[i + w]
                else -> mag[i - w - 1] to mag[i + w + 1]
            }
            if (m >= a && m >= b) nms[i] = m
        }
        // Hysteresis thresholds from the magnitude distribution, not the mean
        // (the mean is dragged around by text density).
        // Percentile via histogram: sorting every magnitude boxed tens of
        // thousands of Floats per frame and dominated live-analysis time.
        val hist = IntArray(1024)
        var magCount = 0
        for (m in nms) if (m > 0f) {
            hist[min(1023, m.toInt())]++; magCount++
        }
        if (magCount < 60) return Result(FULL_FRAME.copyOf(), false, 0f)
        fun pct(p: Double): Float {
            val target = (magCount * p).toInt()
            var acc = 0
            for (i in hist.indices) {
                acc += hist[i]
                if (acc >= target) return i.toFloat()
            }
            return 1023f
        }
        val high = max(90f, pct(0.90))
        val low = max(45f, high * 0.42f)
        val edgeMask = hysteresis(nms, w, h, low, high)

        // ---- Candidate generation from independent strategies ----
        val masks = mutableListOf<BooleanArray>()
        masks.add(dilate(edgeMask, w, h, 2))                       // edge components
        val otsu = otsuThreshold(blur)
        masks.add(BooleanArray(n) { blur[it] > otsu })             // bright page
        masks.add(BooleanArray(n) { blur[it] <= otsu })            // dark page
        val adaptive = adaptiveMask(blur, w, h, offset = 14f)
        masks.add(adaptive)                                        // brighter than local mean
        masks.add(BooleanArray(n) { !adaptive[it] })               // darker than local mean
        masks.add(BooleanArray(n) { sat[it] < 48f && blur[it] > 95f }) // white paper, coloured desk

        val candidates = mutableListOf<Array<FloatArray>>()
        val seen = HashSet<Long>()
        fun addCandidate(raw: List<FloatArray>) {
            val ordered = orderQuad(raw) ?: return
            var key = 0L
            for (p in ordered) {
                key = key * 31 + (p[0] * 40).toInt()
                key = key * 31 + (p[1] * 40).toInt()
            }
            if (seen.add(key)) candidates.add(ordered)
        }

        for ((index, mask) in masks.withIndex()) {
            val cleaned = if (index == 0) mask else open(close(mask, w, h, 2), w, h, 1)
            for (component in largestComponents(cleaned, w, h, maxCount = 4)) {
                val boundary = boundaryPoints(component, cleaned, w, h)
                if (boundary.size < 24) continue
                val hull = convexHull(boundary)
                if (hull.size < 4) continue
                // Douglas-Peucker at several epsilons: a real page outline
                // collapses to exactly 4 points at some epsilon.
                val perimeter = polygonPerimeter(hull)
                for (epsFrac in doubleArrayOf(0.008, 0.012, 0.018, 0.025, 0.035, 0.05)) {
                    val approx = approxPolygon(hull, perimeter * epsFrac)
                    if (approx.size == 4) addCandidate(approx)
                }
                addCandidate(hullExtremes(hull))
                minAreaRect(hull)?.let { addCandidate(it) }
            }
        }
        if (candidates.isEmpty()) return Result(FULL_FRAME.copyOf(), false, 0f)

        // ---- Score every candidate, keep the best ----
        // Among near-tied candidates prefer the SMALLEST: on a light
        // patterned cloth an inflated quad that swallows cloth around the
        // page scores almost as well as the tight page quad (cloth pattern
        // supplies perimeter edges), and the tight one is the true page.
        val scored = candidates.map { it to score(it, w, h, nms, low, blur, sat, priorQuad) }
        val topScore = scored.maxOf { it.second }
        val nearBest = scored.filter { it.second >= topScore - 0.03f }
        val (winner, bestScore) = nearBest.minByOrNull {
            abs(polygonArea(it.first))
        } ?: return Result(FULL_FRAME.copyOf(), false, 0f)
        if (bestScore < CONFIDENCE_THRESHOLD) {
            return Result(FULL_FRAME.copyOf(), false, bestScore)
        }

        // Refine sides by fitting lines to strong edge pixels near each side.
        val refined = refine(winner, w, h, edgeMask) ?: winner
        val refinedScore = score(refined, w, h, nms, low, blur, sat, priorQuad)
        val chosen = if (refinedScore >= bestScore - 0.04f) refined else winner
        val confidence = max(bestScore, refinedScore)

        // Tiny inset so no dark background rim survives the crop; page
        // margins keep content safe at 0.2% in.
        val cx = chosen.sumOf { it[0].toDouble() }.toFloat() / 4f
        val cy = chosen.sumOf { it[1].toDouble() }.toFloat() / 4f
        val flat = FloatArray(8)
        for (i in 0 until 4) {
            flat[i * 2] = ((cx + (chosen[i][0] - cx) * 0.998f) / w).coerceIn(0f, 1f)
            flat[i * 2 + 1] = ((cy + (chosen[i][1] - cy) * 0.998f) / h).coerceIn(0f, 1f)
        }
        return Result(flat, true, confidence)
    }

    // ------------------------------------------------------------------
    // Scoring
    // ------------------------------------------------------------------

    private fun score(
        quad: Array<FloatArray>, w: Int, h: Int,
        nms: FloatArray, low: Float, gray: FloatArray, sat: FloatArray,
        priorQuad: FloatArray? = null
    ): Float {
        val area = abs(polygonArea(quad)) / (w * h).toFloat()
        if (area < 0.10f || area > 0.96f) return -1f
        val sides = FloatArray(4) { dist(quad[it], quad[(it + 1) % 4]) }
        val diag = hypot(w.toFloat(), h.toFloat())
        if (sides.any { it < diag * 0.14f }) return -1f
        // Convexity: all cross products same sign.
        var sign = 0
        for (i in 0 until 4) {
            val a = quad[i]; val b = quad[(i + 1) % 4]; val c = quad[(i + 2) % 4]
            val cross = (b[0] - a[0]) * (c[1] - b[1]) - (b[1] - a[1]) * (c[0] - b[0])
            if (abs(cross) < 1f) return -1f
            val s = if (cross > 0) 1 else -1
            if (sign == 0) sign = s else if (s != sign) return -1f
        }
        // Corner angles: documents are near-rectangles even in perspective.
        var angleScore = 0f
        for (i in 0 until 4) {
            val prev = quad[(i + 3) % 4]; val cur = quad[i]; val next = quad[(i + 1) % 4]
            val v1x = prev[0] - cur[0]; val v1y = prev[1] - cur[1]
            val v2x = next[0] - cur[0]; val v2y = next[1] - cur[1]
            val cosA = ((v1x * v2x + v1y * v2y) /
                (hypot(v1x, v1y) * hypot(v2x, v2y))).coerceIn(-1f, 1f)
            val deg = Math.toDegrees(kotlin.math.acos(cosA.toDouble())).toFloat()
            if (deg < 42f || deg > 138f) return -1f
            angleScore += 1f - min(1f, abs(deg - 90f) / 55f)
        }
        angleScore /= 4f
        // Opposite sides should be comparable (perspective allows ~2x).
        val opp1 = min(sides[0], sides[2]) / max(sides[0], sides[2])
        val opp2 = min(sides[1], sides[3]) / max(sides[1], sides[3])
        if (opp1 < 0.38f || opp2 < 0.38f) return -1f
        val oppScore = (opp1 + opp2) / 2f
        // Aspect ratio of the page itself.
        val horiz = (sides[0] + sides[2]) / 2f
        val vert = (sides[1] + sides[3]) / 2f
        val aspect = max(horiz, vert) / min(horiz, vert)
        if (aspect > 3.1f) return -1f
        val aspectScore = when {
            aspect <= 1.75f -> 1f
            aspect <= 2.3f -> 0.75f
            else -> 0.45f
        }
        val areaScore = when {
            area in 0.22f..0.80f -> 1f
            area in 0.16f..0.88f -> 0.68f
            else -> 0.30f
        }
        // Prefer a page near the frame centre/guide over a bright object
        // (e.g. a laptop screen) occupying the top of the frame.
        val centroidX = quad.sumOf { it[0].toDouble() }.toFloat() / 4f / w
        val centroidY = quad.sumOf { it[1].toDouble() }.toFloat() / 4f / h
        val centreDist = hypot(centroidX - 0.5f, centroidY - 0.46f)
        val centreScore = (1f - centreDist / 0.62f).coerceIn(0f, 1f)
        // Paper is usually bright and low-saturation; a lit colour screen
        // is highly saturated inside. Mild weight so coloured covers pass.
        var satSum = 0f; var satCount = 0; var brightSum = 0f; var paperHits = 0
        for (i in 0 until 14) for (j in 0 until 14) {
            val pt = quadPoint(quad, (i + 0.5f) / 14f, (j + 0.5f) / 14f)
            val x = pt[0].toInt(); val y = pt[1].toInt()
            if (x in 0 until w && y in 0 until h) {
                val s = sat[y * w + x]; val g = gray[y * w + x]
                satSum += s; brightSum += g; satCount++
                if (s < 55f && g > 105f) paperHits++
            }
        }
        val paperScore = if (satCount == 0) 0.5f else {
            val meanSat = satSum / satCount
            val meanBright = brightSum / satCount
            (0.65f * (1f - (meanSat / 130f).coerceIn(0f, 1f)) +
                0.35f * ((meanBright - 70f) / 130f).coerceIn(0f, 1f))
        }
        // Paper fill: a tight quad is mostly bright low-saturation paper
        // inside; an inflated quad swallowing patterned cloth is not.
        val paperFillScore = if (satCount == 0) 0.5f
            else (paperHits.toFloat() / satCount).coerceIn(0f, 1f)
        // Border band just inside the perimeter: on a tight quad it is
        // blank paper margin; on an inflated quad it is cloth/desk. This is
        // the sharpest discriminator against frame inflation.
        var bandHits = 0; var bandCount = 0
        for (side in 0 until 4) {
            val a = quad[side]; val b = quad[(side + 1) % 4]
            for (s in 0..24) {
                val t = 0.04f + 0.92f * s / 24f
                // 3% of the way from this side toward the opposite side.
                val u = when (side) { 0 -> t; 1 -> 0.97f; 2 -> 1f - t; else -> 0.03f }
                val v = when (side) { 0 -> 0.03f; 1 -> t; 2 -> 0.97f; else -> 1f - t }
                val pt = quadPoint(quad, u, v)
                val x = pt[0].toInt(); val y = pt[1].toInt()
                if (x in 0 until w && y in 0 until h) {
                    bandCount++
                    if (sat[y * w + x] < 60f && gray[y * w + x] > 100f) bandHits++
                }
            }
        }
        val borderScore = if (bandCount == 0) 0.5f
            else (bandHits.toFloat() / bandCount).coerceIn(0f, 1f)
        // Edge support: strong gradients should hug the whole perimeter.
        var supported = 0; var samples = 0; var magSum = 0f
        for (side in 0 until 4) {
            val a = quad[side]; val b = quad[(side + 1) % 4]
            val dx = b[0] - a[0]; val dy = b[1] - a[1]
            val len = hypot(dx, dy)
            val nx = -dy / len; val ny = dx / len
            val steps = 56
            for (s in 0..steps) {
                val t = 0.03f + 0.94f * s / steps
                val cxp = a[0] + dx * t; val cyp = a[1] + dy * t
                var bestMag = 0f
                for (off in -3..3) {
                    val x = (cxp + nx * off).toInt(); val y = (cyp + ny * off).toInt()
                    if (x in 0 until w && y in 0 until h) {
                        bestMag = max(bestMag, nms[y * w + x])
                    }
                }
                samples++
                if (bestMag >= low) supported++
                magSum += min(1f, bestMag / (low * 2.4f))
            }
        }
        val edgeScore = 0.65f * (supported.toFloat() / samples) + 0.35f * (magSum / samples)
        // Inside/outside contrast: page vs the ring just outside it.
        val contrastScore = contrast(quad, w, h, gray)
        // A quad glued to all four frame edges is usually the frame itself.
        var touching = 0
        for (p in quad) {
            if (p[0] < w * 0.012f || p[0] > w * 0.988f) touching++
            if (p[1] < h * 0.012f || p[1] > h * 0.988f) touching++
        }
        val framePenalty = if (touching >= 7 && area > 0.94f) 0.22f else 0f
        // Interior texture: a keyboard or patterned desk is strong edges
        // everywhere inside the quad; a printed page is mostly blank between
        // text lines. Mild penalty only, so dense text still passes.
        var texHits = 0; var texSamples = 0
        val texGrid = 22
        for (i in 0 until texGrid) for (j in 0 until texGrid) {
            val pt = quadPoint(quad, (i + 0.5f) / texGrid, (j + 0.5f) / texGrid)
            val x = pt[0].toInt(); val y = pt[1].toInt()
            if (x in 0 until w && y in 0 until h) {
                texSamples++
                if (nms[y * w + x] >= low) texHits++
            }
        }
        val texFrac = if (texSamples == 0) 0f else texHits.toFloat() / texSamples
        val texturePenalty = min(0.09f, max(0f, texFrac - 0.36f) * 0.30f)
        // Temporal prior: reward staying on the page already being tracked.
        var priorBonus = 0f
        if (priorQuad != null && priorQuad.size == 8) {
            var meanDiff = 0f
            for (i in 0 until 4) {
                meanDiff += abs(quad[i][0] / w - priorQuad[i * 2]) +
                    abs(quad[i][1] / h - priorQuad[i * 2 + 1])
            }
            meanDiff /= 8f
            priorBonus = 0.07f * (1f - min(1f, meanDiff / 0.14f))
        }

        return (0.26f * edgeScore + 0.12f * contrastScore + 0.11f * angleScore +
            0.08f * oppScore + 0.07f * areaScore + 0.07f * aspectScore +
            0.06f * centreScore + 0.06f * paperScore +
            0.09f * paperFillScore + 0.08f * borderScore - framePenalty -
            texturePenalty + priorBonus)
            .coerceIn(0f, 1f)
    }

    private fun contrast(quad: Array<FloatArray>, w: Int, h: Int, gray: FloatArray): Float {
        fun sample(u: Float, v: Float): Float? {
            // Bilinear position inside the quad.
            val topX = quad[0][0] + (quad[1][0] - quad[0][0]) * u
            val topY = quad[0][1] + (quad[1][1] - quad[0][1]) * u
            val botX = quad[3][0] + (quad[2][0] - quad[3][0]) * u
            val botY = quad[3][1] + (quad[2][1] - quad[3][1]) * u
            val x = (topX + (botX - topX) * v).toInt()
            val y = (topY + (botY - topY) * v).toInt()
            return if (x in 0 until w && y in 0 until h) gray[y * w + x] else null
        }
        var inSum = 0f; var inCount = 0
        val grid = 18
        for (i in 0 until grid) for (j in 0 until grid) {
            sample((i + 0.5f) / grid, (j + 0.5f) / grid)?.let { inSum += it; inCount++ }
        }
        if (inCount == 0) return 0f
        val inMean = inSum / inCount
        // Ring outside: same grid pushed away from the centroid.
        val cx = quad.sumOf { it[0].toDouble() }.toFloat() / 4f
        val cy = quad.sumOf { it[1].toDouble() }.toFloat() / 4f
        var outSum = 0f; var outCount = 0
        for (i in 0 until grid) {
            val u = i.toFloat() / (grid - 1)
            for ((uu, vv) in listOf(u to -0.055f, u to 1.055f, -0.055f to u, 1.055f to u)) {
                val p = quadPoint(quad, uu, vv)
                val x = (cx + (p[0] - cx) * 1.0f).toInt()
                val y = (cy + (p[1] - cy) * 1.0f).toInt()
                if (x in 0 until w && y in 0 until h) { outSum += gray[y * w + x]; outCount++ }
            }
        }
        if (outCount < 8) return 0.35f // page fills the frame; neutral
        val diff = abs(inMean - outSum / outCount)
        return min(1f, diff / 55f)
    }

    private fun quadPoint(quad: Array<FloatArray>, u: Float, v: Float): FloatArray {
        val topX = quad[0][0] + (quad[1][0] - quad[0][0]) * u
        val topY = quad[0][1] + (quad[1][1] - quad[0][1]) * u
        val botX = quad[3][0] + (quad[2][0] - quad[3][0]) * u
        val botY = quad[3][1] + (quad[2][1] - quad[3][1]) * u
        return floatArrayOf(topX + (botX - topX) * v, topY + (botY - topY) * v)
    }

    // ------------------------------------------------------------------
    // Side refinement by line fitting
    // ------------------------------------------------------------------

    private fun refine(
        quad: Array<FloatArray>, w: Int, h: Int, edgeMask: BooleanArray
    ): Array<FloatArray>? {
        var edgeIdx = IntArray(4096)
        var edgeCount = 0
        for (i in edgeMask.indices) {
            if (edgeMask[i]) {
                if (edgeCount == edgeIdx.size) edgeIdx = edgeIdx.copyOf(edgeIdx.size * 2)
                edgeIdx[edgeCount++] = i
            }
        }
        if (edgeCount < 80) return null
        val lines = arrayOfNulls<FloatArray>(4) // [a,b,c] with a*x+b*y=c, |(a,b)|=1
        for (side in 0 until 4) {
            val a = quad[side]; val b = quad[(side + 1) % 4]
            val dx = b[0] - a[0]; val dy = b[1] - a[1]
            val len2 = dx * dx + dy * dy
            val len = sqrt(len2)
            var near = IntArray(512)
            var nearCount = 0
            for (e in 0 until edgeCount) {
                val idx = edgeIdx[e]
                val px = (idx % w).toFloat(); val py = (idx / w).toFloat()
                val t = ((px - a[0]) * dx + (py - a[1]) * dy) / len2
                if (t < 0.04f || t > 0.96f) continue
                val projX = a[0] + dx * t; val projY = a[1] + dy * t
                if (hypot(px - projX, py - projY) <= 4.5f) {
                    if (nearCount == near.size) near = near.copyOf(near.size * 2)
                    near[nearCount++] = idx
                }
            }
            if (nearCount < max(18, (len * 0.25f).toInt())) return null
            // Total least squares.
            var sumX = 0.0; var sumY = 0.0
            for (e in 0 until nearCount) {
                sumX += (near[e] % w).toDouble(); sumY += (near[e] / w).toDouble()
            }
            val mx = (sumX / nearCount).toFloat()
            val my = (sumY / nearCount).toFloat()
            var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            for (e in 0 until nearCount) {
                val ex = (near[e] % w).toDouble() - mx
                val ey = (near[e] / w).toDouble() - my
                sxx += ex * ex; syy += ey * ey; sxy += ex * ey
            }
            val theta = 0.5 * atan2(2 * sxy, sxx - syy)
            val dirX = cos(theta).toFloat(); val dirY = sin(theta).toFloat()
            // Direction must roughly match the side direction.
            if (abs(dirX * dx / len + dirY * dy / len) < 0.86f) return null
            val na = -dirY; val nb = dirX
            lines[side] = floatArrayOf(na, nb, na * mx + nb * my)
        }
        val corners = Array(4) { i ->
            val l1 = lines[(i + 3) % 4]!!; val l2 = lines[i]!!
            val det = l1[0] * l2[1] - l2[0] * l1[1]
            if (abs(det) < 0.08f) return null
            val x = (l1[2] * l2[1] - l2[2] * l1[1]) / det
            val y = (l1[0] * l2[2] - l2[0] * l1[2]) / det
            if (x < -w * 0.05f || x > w * 1.05f || y < -h * 0.05f || y > h * 1.05f) return null
            floatArrayOf(x.coerceIn(0f, w - 1f), y.coerceIn(0f, h - 1f))
        }
        return orderQuad(corners.toList())
    }

    // ------------------------------------------------------------------
    // Image primitives
    // ------------------------------------------------------------------

    private fun gaussianBlur(src: FloatArray, w: Int, h: Int): FloatArray {
        val kernel = floatArrayOf(1f, 4f, 6f, 4f, 1f)
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0f
            for (k in -2..2) {
                val xx = (x + k).coerceIn(0, w - 1)
                sum += kernel[k + 2] * src[y * w + xx]
            }
            tmp[y * w + x] = sum / 16f
        }
        for (y in 0 until h) for (x in 0 until w) {
            var sum = 0f
            for (k in -2..2) {
                val yy = (y + k).coerceIn(0, h - 1)
                sum += kernel[k + 2] * tmp[yy * w + x]
            }
            out[y * w + x] = sum / 16f
        }
        return out
    }

    private fun hysteresis(nms: FloatArray, w: Int, h: Int, low: Float, high: Float): BooleanArray {
        val out = BooleanArray(w * h)
        val stack = ArrayDeque<Int>()
        for (i in nms.indices) if (nms[i] >= high) { out[i] = true; stack.add(i) }
        while (stack.isNotEmpty()) {
            val i = stack.removeLast()
            val x = i % w; val y = i / w
            for (dy in -1..1) for (dx in -1..1) {
                val nx = x + dx; val ny = y + dy
                if (nx !in 0 until w || ny !in 0 until h) continue
                val j = ny * w + nx
                if (!out[j] && nms[j] >= low) { out[j] = true; stack.add(j) }
            }
        }
        return out
    }

    private fun otsuThreshold(gray: FloatArray): Float {
        val hist = IntArray(256)
        for (v in gray) hist[v.toInt().coerceIn(0, 255)]++
        val total = gray.size.toDouble()
        val sumAll = hist.indices.sumOf { it * hist[it].toDouble() }
        var sumB = 0.0; var wB = 0; var best = -1.0; var threshold = 127f
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = gray.size - wB
            if (wF == 0) break
            sumB += t * hist[t].toDouble()
            val mB = sumB / wB; val mF = (sumAll - sumB) / wF
            val between = wB.toDouble() * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; threshold = t.toFloat() }
        }
        return threshold
    }

    private fun adaptiveMask(gray: FloatArray, w: Int, h: Int, offset: Float): BooleanArray {
        val integral = DoubleArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var row = 0.0
            for (x in 0 until w) {
                row += gray[y * w + x]
                integral[(y + 1) * (w + 1) + x + 1] = integral[y * (w + 1) + x + 1] + row
            }
        }
        val radius = max(10, min(w, h) / 14)
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val y1 = max(0, y - radius); val y2 = min(h - 1, y + radius)
            for (x in 0 until w) {
                val x1 = max(0, x - radius); val x2 = min(w - 1, x + radius)
                val count = (x2 - x1 + 1) * (y2 - y1 + 1)
                val sum = integral[(y2 + 1) * (w + 1) + x2 + 1] -
                    integral[y1 * (w + 1) + x2 + 1] -
                    integral[(y2 + 1) * (w + 1) + x1] +
                    integral[y1 * (w + 1) + x1]
                out[y * w + x] = gray[y * w + x] > (sum / count).toFloat() + offset
            }
        }
        return out
    }

    // Separable dilation/erosion: a (2r+1)x(2r+1) window factors into a
    // horizontal then a vertical 1-D pass, roughly halving morphology cost
    // versus repeating 3x3 passes — this runs on 5 masks every frame.
    private fun dilate(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0) return mask
        val tmp = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var any = false
                val x1 = max(0, x - radius); val x2 = min(w - 1, x + radius)
                for (xx in x1..x2) if (mask[row + xx]) { any = true; break }
                tmp[row + x] = any
            }
        }
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val y1 = max(0, y - radius); val y2 = min(h - 1, y + radius)
            for (x in 0 until w) {
                var any = false
                for (yy in y1..y2) if (tmp[yy * w + x]) { any = true; break }
                out[y * w + x] = any
            }
        }
        return out
    }

    private fun erode(mask: BooleanArray, w: Int, h: Int, radius: Int): BooleanArray {
        if (radius <= 0) return mask
        val tmp = BooleanArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var all = x - radius >= 0 && x + radius < w
                if (all) {
                    for (xx in x - radius..x + radius) {
                        if (!mask[row + xx]) { all = false; break }
                    }
                }
                tmp[row + x] = all
            }
        }
        val out = BooleanArray(w * h)
        for (y in 0 until h) {
            val fitsY = y - radius >= 0 && y + radius < h
            for (x in 0 until w) {
                var all = fitsY
                if (all) {
                    for (yy in y - radius..y + radius) {
                        if (!tmp[yy * w + x]) { all = false; break }
                    }
                }
                out[y * w + x] = all
            }
        }
        return out
    }

    private fun close(mask: BooleanArray, w: Int, h: Int, r: Int) = erode(dilate(mask, w, h, r), w, h, r)
    private fun open(mask: BooleanArray, w: Int, h: Int, r: Int) = dilate(erode(mask, w, h, r), w, h, r)

    /** Largest connected components as pixel-index lists (4-connectivity). */
    private fun largestComponents(
        mask: BooleanArray, w: Int, h: Int, maxCount: Int
    ): List<IntArray> {
        val label = IntArray(w * h) { -1 }
        val components = mutableListOf<IntArray>()
        val stack = ArrayDeque<Int>()
        for (start in mask.indices) {
            if (!mask[start] || label[start] >= 0) continue
            val id = components.size
            // Growable primitive buffer: MutableList<Int> boxed every pixel.
            var pixels = IntArray(1024)
            var pixelCount = 0
            label[start] = id; stack.add(start)
            while (stack.isNotEmpty()) {
                val i = stack.removeLast()
                if (pixelCount == pixels.size) pixels = pixels.copyOf(pixels.size * 2)
                pixels[pixelCount++] = i
                val x = i % w; val y = i / w
                if (x > 0 && mask[i - 1] && label[i - 1] < 0) { label[i - 1] = id; stack.add(i - 1) }
                if (x < w - 1 && mask[i + 1] && label[i + 1] < 0) { label[i + 1] = id; stack.add(i + 1) }
                if (y > 0 && mask[i - w] && label[i - w] < 0) { label[i - w] = id; stack.add(i - w) }
                if (y < h - 1 && mask[i + w] && label[i + w] < 0) { label[i + w] = id; stack.add(i + w) }
            }
            components.add(pixels.copyOf(pixelCount))
        }
        val minArea = (w * h * 0.035f).toInt()
        val maxArea = (w * h * 0.99f).toInt()
        return components
            .filter { it.size in minArea..maxArea }
            .sortedByDescending { it.size }
            .take(maxCount)
    }

    private fun boundaryPoints(
        component: IntArray, mask: BooleanArray, w: Int, h: Int
    ): List<FloatArray> {
        val pts = mutableListOf<FloatArray>()
        val step = max(1, component.size / 6000)
        for (idx in component.indices step step) {
            val i = component[idx]
            val x = i % w; val y = i / w
            val boundary = x == 0 || y == 0 || x == w - 1 || y == h - 1 ||
                !mask[i - 1] || !mask[i + 1] || !mask[i - w] || !mask[i + w]
            if (boundary) pts.add(floatArrayOf(x.toFloat(), y.toFloat()))
        }
        return pts
    }

    // ------------------------------------------------------------------
    // Geometry
    // ------------------------------------------------------------------

    private fun dist(a: FloatArray, b: FloatArray) = hypot(a[0] - b[0], a[1] - b[1])

    private fun polygonArea(pts: Array<FloatArray>): Float {
        var sum = 0f
        for (i in pts.indices) {
            val a = pts[i]; val b = pts[(i + 1) % pts.size]
            sum += a[0] * b[1] - b[0] * a[1]
        }
        return sum / 2f
    }

    private fun polygonPerimeter(pts: List<FloatArray>): Double {
        var sum = 0.0
        for (i in pts.indices) sum += dist(pts[i], pts[(i + 1) % pts.size]).toDouble()
        return sum
    }

    /** Order 4 points as TL, TR, BR, BL; null when degenerate. */
    private fun orderQuad(raw: List<FloatArray>): Array<FloatArray>? {
        if (raw.size != 4) return null
        val cx = raw.sumOf { it[0].toDouble() }.toFloat() / 4f
        val cy = raw.sumOf { it[1].toDouble() }.toFloat() / 4f
        val sorted = raw.sortedBy { atan2((it[1] - cy).toDouble(), (it[0] - cx).toDouble()) }
        // sorted is CCW/CW around centroid starting at angle -pi; rotate so
        // the point with smallest x+y (top-left) comes first.
        var start = 0
        for (i in 1 until 4) {
            if (sorted[i][0] + sorted[i][1] < sorted[start][0] + sorted[start][1]) start = i
        }
        val rotated = List(4) { sorted[(start + it) % 4] }
        // Ensure clockwise in image coordinates (TL -> TR -> BR -> BL).
        val area = polygonArea(rotated.toTypedArray())
        if (abs(area) < 4f) return null
        val ordered = if (area > 0) rotated else listOf(rotated[0], rotated[3], rotated[2], rotated[1])
        return ordered.toTypedArray()
    }

    private fun convexHull(points: List<FloatArray>): List<FloatArray> {
        val sorted = points.distinctBy { it[0].toInt() * 100000 + it[1].toInt() }
            .sortedWith(compareBy({ it[0] }, { it[1] }))
        if (sorted.size < 4) return sorted
        fun cross(o: FloatArray, a: FloatArray, b: FloatArray) =
            (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val lower = mutableListOf<FloatArray>()
        for (p in sorted) {
            while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), p) <= 0f) {
                lower.removeAt(lower.size - 1)
            }
            lower.add(p)
        }
        val upper = mutableListOf<FloatArray>()
        for (p in sorted.reversed()) {
            while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), p) <= 0f) {
                upper.removeAt(upper.size - 1)
            }
            upper.add(p)
        }
        return lower.dropLast(1) + upper.dropLast(1)
    }

    private fun hullExtremes(hull: List<FloatArray>): List<FloatArray> {
        var tl = hull[0]; var tr = hull[0]; var br = hull[0]; var bl = hull[0]
        for (p in hull) {
            if (p[0] + p[1] < tl[0] + tl[1]) tl = p
            if (p[0] - p[1] > tr[0] - tr[1]) tr = p
            if (p[0] + p[1] > br[0] + br[1]) br = p
            if (p[0] - p[1] < bl[0] - bl[1]) bl = p
        }
        return listOf(tl, tr, br, bl)
    }

    /** Douglas-Peucker on a closed polygon. */
    private fun approxPolygon(hull: List<FloatArray>, epsilon: Double): List<FloatArray> {
        if (hull.size <= 4) return hull
        // Split the ring at the two farthest-apart points, simplify each chain.
        var ia = 0; var ib = 0; var best = -1f
        for (i in hull.indices) for (j in i + 1 until hull.size) {
            val d = dist(hull[i], hull[j])
            if (d > best) { best = d; ia = i; ib = j }
        }
        val chain1 = (ia..ib).map { hull[it] }
        val chain2 = (ib until hull.size).map { hull[it] } + (0..ia).map { hull[it] }
        val s1 = simplifyChain(chain1, epsilon)
        val s2 = simplifyChain(chain2, epsilon)
        return s1.dropLast(1) + s2.dropLast(1)
    }

    private fun simplifyChain(chain: List<FloatArray>, epsilon: Double): List<FloatArray> {
        if (chain.size <= 2) return chain
        val keep = BooleanArray(chain.size)
        keep[0] = true; keep[chain.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>()
        stack.add(0 to chain.size - 1)
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            if (b <= a + 1) continue
            var far = -1; var farDist = epsilon
            for (i in a + 1 until b) {
                val d = pointLineDistance(chain[i], chain[a], chain[b]).toDouble()
                if (d > farDist) { farDist = d; far = i }
            }
            if (far >= 0) {
                keep[far] = true
                stack.add(a to far); stack.add(far to b)
            }
        }
        return chain.filterIndexed { i, _ -> keep[i] }
    }

    private fun pointLineDistance(p: FloatArray, a: FloatArray, b: FloatArray): Float {
        val dx = b[0] - a[0]; val dy = b[1] - a[1]
        val len = hypot(dx, dy)
        if (len == 0f) return dist(p, a)
        return abs((p[0] - a[0]) * dy - (p[1] - a[1]) * dx) / len
    }

    /** Minimum-area rectangle over hull edge orientations (rotating calipers). */
    private fun minAreaRect(hull: List<FloatArray>): List<FloatArray>? {
        if (hull.size < 4) return null
        var bestArea = Float.MAX_VALUE
        var best: List<FloatArray>? = null
        val step = max(1, hull.size / 60)
        var i = 0
        while (i < hull.size) {
            val a = hull[i]; val b = hull[(i + 1) % hull.size]
            val angle = atan2((b[1] - a[1]).toDouble(), (b[0] - a[0]).toDouble())
            val cosA = cos(-angle).toFloat(); val sinA = sin(-angle).toFloat()
            var minX = Float.MAX_VALUE; var maxX = -Float.MAX_VALUE
            var minY = Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (p in hull) {
                val rx = p[0] * cosA - p[1] * sinA
                val ry = p[0] * sinA + p[1] * cosA
                minX = min(minX, rx); maxX = max(maxX, rx)
                minY = min(minY, ry); maxY = max(maxY, ry)
            }
            val area = (maxX - minX) * (maxY - minY)
            if (area < bestArea) {
                bestArea = area
                val cosB = cos(angle).toFloat(); val sinB = sin(angle).toFloat()
                best = listOf(
                    floatArrayOf(minX, minY), floatArrayOf(maxX, minY),
                    floatArrayOf(maxX, maxY), floatArrayOf(minX, maxY)
                ).map { p ->
                    floatArrayOf(p[0] * cosB - p[1] * sinB, p[0] * sinB + p[1] * cosB)
                }
            }
            i += step
        }
        return best
    }
}
