package com.scanmaster

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Matrix
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Full native scanner screen (original implementation, v4.0 camera rebuild).
 *
 * A dedicated Activity owns the CameraX lifecycle directly: the React Native
 * embedded PreviewView stayed black on the user's S23 Ultra (v3.0/v3.1).
 *
 * Result contract (backwards compatible, see finishWith*):
 *  - RESULT_OK extras: "pages" (JSON array string of
 *    {path, originalPath, corners[8], mode, enhance}), "mode" (UI mode key),
 *    "qr" (only for QR). These are exactly what ScanModule already reads.
 *  - Added extras (ignored by the old ScanModule, forwarded once it is
 *    updated): "action" = pages|qr|tools|import_images|import_files,
 *    "captureMode", "batch", "enhance", "hd".
 *  - Input extras: "mode", "batch" (existing) + optional "enhance", "hd",
 *    "autoCapture".
 * Only CAMERA permission is requested; import/tools return a result for RN
 * to handle, so no storage permission is ever needed (Play Protect).
 */
class ScannerActivity : AppCompatActivity() {

    private data class Page(
        var path: String,
        // Full uncropped capture: only the corner editor may use it.
        val originalPath: String,
        // Normalized TL,TR,BR,BL on originalPath; editable in review.
        var corners: FloatArray,
        val detected: Boolean = true,
        val mode: String,
        val enhance: Boolean,
        // Cropped, unfiltered page. Filters are a non-destructive layer
        // on top of this; switching back to "original" must return here,
        // never to the full uncropped capture (v4.7.1 crop-loss fix).
        var basePath: String = path,
        var filter: String = "original",
        // Replayable edit state (v4.9.1): re-cropping from the original
        // re-applies rotation, dewarp, erases and the filter in order,
        // so editing the crop never silently drops earlier edits.
        var rotation: Int = 0,
        var dewarped: Boolean = false,
        val eraseRects: MutableList<FloatArray> = mutableListOf()
    )

    private data class UiMode(
        val key: String, val label: String, val icon: String,
        val captureMode: String, val guide: String
    )

    // Mode strip. Modes without a dedicated camera flow (text/word/signature/
    // smart-erase) scan as a normal document and pass their key in the result
    // so RN can route the page (OCR, Word export, signature, erase tools).
    private val modes = listOf(
        UiMode("text", "نص", "T", "document", "صوّر الصفحة وهنستخرج النص"),
        UiMode("word", "Word", "W", "document", "صوّر الصفحة للتحويل إلى Word"),
        UiMode("signature", "توقيع", "✎", "document", "صوّر التوقيع على ورقة بيضاء"),
        UiMode("scan", "مسح", "▣", "document", "وجّه الكاميرا على الورقة كلها"),
        UiMode("smart_erase", "محو ذكي", "✦", "document", "صوّر الصفحة وهننضّف الخلفية"),
        UiMode("id", "بطاقة هوية", "▭", "id", "صوّر وجه البطاقة الأول وبعدين ظهرها"),
        UiMode("passport", "باسبور", "▯", "passport", "صفحة البيانات مستوية بدون لمعة"),
        UiMode("book", "كتاب", "▤", "book", "افتح الكتاب على صفحتين متقابلتين"),
        UiMode("qr", "QR", "▦", "qr", "وجّه الكاميرا على الكود")
    )

    private var uiMode = "scan"
    private val captureMode: String get() = modes.first { it.key == uiMode }.captureMode
    private var batch = false
    private var autoCapture = true
    private var enhance = false
    private var hd = true
    private var gridOn = false
    private var torchOn = false
    private var busy = false
    private val pages = mutableListOf<Page>()
    private var reviewIndex = -1

    // ---- live detection / temporal tracking state ----
    @Volatile private var detectedQuad: FloatArray? = null
    @Volatile private var detectedConfidence = 0f
    @Volatile private var analysisAspect = 0.5625f // rotated analysis w/h
    @Volatile private var detectionState = "search"
    private var smoothedQuad: FloatArray? = null
    private var pendingJump: FloatArray? = null
    private var pendingJumpCount = 0
    private var missCount = 0
    private var stableCount = 0
    private var stableSince = 0L
    private var lastAutoAt = 0L
    private var needQuadReset = false
    private var lastAnalysisAt = 0L
    @Volatile private var analysisIntervalMs = 90L
    private var lastStatusText = ""

    private lateinit var previewView: PreviewView
    private lateinit var guideView: GuideView
    private lateinit var statusPill: TextView
    private lateinit var flashBtn: Button
    private lateinit var enhanceBtn: Button
    private lateinit var hdBtn: Button
    private lateinit var singleBtn: Button
    private lateinit var batchBtn: Button
    private lateinit var batchBar: LinearLayout
    private lateinit var batchThumb: ImageView
    private lateinit var batchCount: TextView
    private val modeButtons = mutableMapOf<String, Button>()
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var reviewOverlay: FrameLayout
    private lateinit var reviewImage: ImageView
    private lateinit var reviewThumbs: LinearLayout
    private lateinit var reviewTitle: TextView
    private lateinit var reviewBusyOverlay: FrameLayout
    private lateinit var reviewBusyText: TextView
    private lateinit var cropOverlay: FrameLayout
    private lateinit var cropView: CropEditorView
    private lateinit var eraseOverlay: FrameLayout
    private lateinit var eraseView: EraseSelectView
    private lateinit var eraseApplyBtn: Button
    private val reviewToolBtns = mutableMapOf<String, Button>()

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val qrBusy = AtomicBoolean(false)
    @Volatile private var qrDone = false
    private var barcodeScanner: BarcodeScanner? = null
    private var font: Typeface? = null
    private var fontBold: Typeface? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pill(bg: Int, radius: Int = 999): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg); cornerRadius = dp(radius).toFloat()
        }

    private fun pillStroke(bg: Int, stroke: Int, radius: Int = 999): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg); cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun scrim(top: Boolean): GradientDrawable =
        GradientDrawable(
            if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(Color.argb(170, 0, 0, 0), Color.argb(0, 0, 0, 0)))

    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            typeface = if (bold) fontBold else font
            gravity = Gravity.CENTER
        }

    /** Small round translucent icon button for the top bar. */
    private fun iconBtn(text: String, size: Float = 17f, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text; textSize = size; setTextColor(Color.WHITE)
            typeface = fontBold; isAllCaps = false
            background = pill(Color.argb(90, 10, 14, 20))
            setPadding(dp(10), dp(5), dp(10), dp(5))
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(40))
                .apply { setMargins(dp(3), 0, dp(3), 0) }
            setOnClickListener { onClick() }
        }

    private fun chip(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text; textSize = 13f; setTextColor(Color.WHITE)
        typeface = fontBold; isAllCaps = false
        background = pill(Color.argb(120, 10, 14, 24))
        setPadding(dp(12), dp(6), dp(12), dp(6))
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val incoming = intent.getStringExtra("mode") ?: "scan"
        uiMode = when {
            incoming == "document" -> "scan"
            modes.any { it.key == incoming } -> incoming
            else -> "scan"
        }
        batch = intent.getBooleanExtra("batch", false)
        enhance = intent.getBooleanExtra("enhance", false)
        hd = intent.getBooleanExtra("hd", true)
        autoCapture = intent.getBooleanExtra("autoCapture", true)
        try {
            font = Typeface.createFromAsset(assets, "fonts/Tajawal-Regular.ttf")
            fontBold = Typeface.createFromAsset(assets, "fonts/Tajawal-Bold.ttf")
        } catch (e: Exception) { /* system font fallback */ }
        buildUi()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.CAMERA), 7001)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7001) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startCamera()
            else showError("إذن الكاميرا مرفوض\nفعّله من إعدادات التطبيق عشان تقدر تمسح")
        }
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        previewView = PreviewView(this).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        root.addView(previewView)
        guideView = GuideView(this)
        root.addView(guideView.apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        })
        installTouchControls()

        // ---- Top bar: close X | flash | enhance | HD | overflow ----
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(38), dp(10), dp(26))
            background = scrim(true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        }
        top.addView(iconBtn("✕", 18f) { onClose() })
        top.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        flashBtn = iconBtn("⚡") { toggleFlash() }
        top.addView(flashBtn)
        enhanceBtn = iconBtn("✦ تحسين", 13f) {
            enhance = !enhance
            toast(if (enhance) "التحسين شغال" else "التحسين مقفول — الأصل زي ما هو")
            refreshUi()
        }
        top.addView(enhanceBtn)
        hdBtn = iconBtn("HD", 13f) {
            if (busy) return@iconBtn
            hd = !hd
            toast(if (hd) "جودة HD" else "جودة عادية — التقاط أسرع")
            refreshUi()
            startCamera() // capture mode/quality are bind-time settings
        }
        top.addView(hdBtn)
        val overflowBtn = iconBtn("⋮", 20f) { }
        overflowBtn.setOnClickListener { showOverflow(overflowBtn) }
        top.addView(overflowBtn)
        root.addView(top)

        statusPill = label("", 13f, Color.WHITE, true).apply {
            background = pill(Color.argb(140, 10, 14, 24))
            setPadding(dp(16), dp(6), dp(16), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(92) }
        }
        root.addView(statusPill)

        // ---- Bottom panel ----
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(235, 8, 10, 14), Color.argb(150, 8, 10, 14))).apply {
                cornerRadii = floatArrayOf(
                    dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                    0f, 0f, 0f, 0f)
            }
            setPadding(dp(10), dp(10), dp(10), dp(18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }

        // Batch bar: thumbnail + count badge, Modify, Complete, undo.
        batchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(4), 0, dp(4), dp(8))
        }
        val thumbWrap = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(58))
            setOnClickListener { if (pages.isNotEmpty()) openReview(pages.size - 1) }
        }
        batchThumb = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            background = pillStroke(Color.argb(160, 255, 255, 255), TEAL, 8)
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) {
                    o.setRoundRect(0, 0, v.width, v.height, dp(8).toFloat())
                }
            }
        }
        thumbWrap.addView(batchThumb)
        batchCount = label("0", 12f, Color.WHITE, true).apply {
            background = pill(TEAL)
            setPadding(dp(6), dp(1), dp(6), dp(1))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END)
        }
        thumbWrap.addView(batchCount)
        batchBar.addView(thumbWrap)
        batchBar.addView(chip("Modify تعديل") {
            if (pages.isNotEmpty()) openReview(pages.size - 1)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(8), 0, dp(4), 0) }
        })
        batchBar.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        batchBar.addView(chip("↩ تراجع") { undoLastPage() }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(4), 0, dp(4), 0) }
        })
        batchBar.addView(chip("✓ Complete إكمال") { finishWithPages() }.apply {
            background = pill(TEAL_DARK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(dp(4), 0, 0, 0) }
        })
        bottom.addView(batchBar)

        // Single / Batch capsule.
        val capsuleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(8))
        }
        val capsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = pill(Color.argb(110, 255, 255, 255))
            setPadding(dp(3), dp(3), dp(3), dp(3))
        }
        singleBtn = chip("Single") { if (batch) { batch = false; refreshUi() } }
        batchBtn = chip("Batch") { if (!batch) { batch = true; refreshUi() } }
        capsule.addView(singleBtn)
        capsule.addView(batchBtn)
        capsuleRow.addView(capsule)
        bottom.addView(capsuleRow)

        // Mode strip (horizontal, scrollable).
        val modesScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val modesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(4))
        }
        for (m in modes) {
            val b = Button(this).apply {
                text = "${m.icon}\n${m.label}"; textSize = 12f
                typeface = fontBold; isAllCaps = false
                setLineSpacing(0f, 1.05f)
                background = pill(Color.TRANSPARENT)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { setMargins(dp(2), 0, dp(2), 0) }
                setOnClickListener { setMode(m.key) }
            }
            modeButtons[m.key] = b
            modesRow.addView(b)
        }
        modesScroll.addView(modesRow)
        bottom.addView(modesScroll)

        // Capture row: all-features | capture | import images/files.
        val captureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(6), dp(6), 0)
        }
        captureRow.addView(sideAction("⊞", "كل الميزات") { finishWithAction("tools") })
        captureRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val captureBtn = Button(this).apply {
            text = ""; isAllCaps = false
            background = captureDrawable()
            elevation = dp(8).toFloat()
            layoutParams = LinearLayout.LayoutParams(dp(78), dp(78))
            setOnClickListener {
                animate().scaleX(0.9f).scaleY(0.9f).setDuration(90)
                    .withEndAction { animate().scaleX(1f).scaleY(1f).setDuration(140).start() }
                    .start()
                capture()
            }
        }
        captureRow.addView(captureBtn)
        captureRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val importCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        importCol.addView(chip("🖼 صور") { finishWithAction("import_images") }.apply {
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, 0, 0, dp(6)) }
        })
        importCol.addView(chip("📄 ملفات") { finishWithAction("import_files") }.apply {
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        captureRow.addView(importCol)
        bottom.addView(captureRow)
        root.addView(bottom)

        progress = ProgressBar(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER)
        }
        root.addView(progress)

        // Error overlay — real message, never silent black.
        errorOverlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setBackgroundColor(Color.argb(235, 10, 10, 10))
            setPadding(dp(28), dp(28), dp(28), dp(28))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        errorText = label("", 17f)
        errorOverlay.addView(errorText)
        errorOverlay.addView(chip("إعادة المحاولة") {
            errorOverlay.visibility = View.GONE; startCamera()
        }.apply { setPadding(dp(22), dp(12), dp(22), dp(12)) })
        errorOverlay.addView(chip("فتح إعدادات التطبيق") {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", packageName, null)))
            } catch (e: Exception) { /* ignore */ }
        }.apply { setPadding(dp(22), dp(12), dp(22), dp(12)) })
        root.addView(errorOverlay)

        reviewOverlay = buildReview()
        root.addView(reviewOverlay)

        setContentView(root)
        refreshUi()
        setStatus("search", guideForMode(), force = true)
    }

    /** White capture circle with a teal ring and soft inner disc. */
    private fun captureDrawable(): LayerDrawable {
        val ring = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.WHITE)
            setStroke(dp(4), TEAL)
        }
        val inner = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.rgb(240, 253, 250))
            setStroke(dp(1), Color.argb(90, 0, 0, 0))
        }
        val layers = LayerDrawable(arrayOf(ring, inner))
        layers.setLayerInset(1, dp(9), dp(9), dp(9), dp(9))
        return layers
    }

    private fun sideAction(icon: String, text: String, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = "$icon\n$text"; textSize = 12f; setTextColor(Color.WHITE)
            typeface = fontBold; isAllCaps = false
            setLineSpacing(0f, 1.1f)
            background = pill(Color.argb(90, 10, 14, 20))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            layoutParams = LinearLayout.LayoutParams(dp(76), ViewGroup.LayoutParams.WRAP_CONTENT)
            setOnClickListener { onClick() }
        }

    /**
     * Post-capture review (v4.9.1 rebuild): this native screen is what the
     * user sees immediately after scanning in Single and Batch, so the
     * professional tools live HERE — crop editing on the full original,
     * filters (incl. AI shadow), dewarp, magic erase, OCR, table-to-Excel
     * and MRZ — not only in the RN screen after saving. Two horizontally
     * scrollable tool rows keep every tool reachable without clipping in
     * RTL; the page image flexes (weight) between header and tools.
     */
    private fun buildReview(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(16, 18, 22))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(38), dp(14), dp(52))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(chip("📷 ورقة تانية") {
            if (!busy) { overlay.visibility = View.GONE; refreshUi() }
        })
        reviewTitle = label("", 18f, Color.WHITE, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(reviewTitle)
        head.addView(chip("✓ إكمال") { if (!busy) finishWithPages() }.apply {
            background = pill(TEAL_DARK)
        })
        col.addView(head)
        col.addView(label("راجع الصفحة وعدّل القص والأدوات قبل الحفظ", 12f,
            Color.argb(190, 255, 255, 255)).apply {
            setPadding(0, dp(4), 0, 0)
        })
        reviewImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                .apply { setMargins(0, dp(10), 0, dp(8)) }
        }
        col.addView(reviewImage)

        // Numbered thumbnails with a page badge; tap to jump between pages.
        val thumbsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        reviewThumbs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        thumbsScroll.addView(reviewThumbs)
        col.addView(thumbsScroll)

        // Tool rows (scrollable, grouped): page editing first with a
        // prominent crop button, then filters + smart tools.
        fun toolRow(): LinearLayout {
            val scroll = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(2), dp(6), dp(2), dp(2))
            }
            scroll.addView(row)
            col.addView(scroll)
            return row
        }
        fun tool(row: LinearLayout, key: String, text: String,
                 prominent: Boolean = false, danger: Boolean = false,
                 fn: () -> Unit) {
            val b = Button(this).apply {
                this.text = text; textSize = if (prominent) 14f else 13f
                setTextColor(Color.WHITE)
                typeface = fontBold; isAllCaps = false
                background = when {
                    prominent -> pill(TEAL_DARK, 14)
                    danger -> pill(Color.argb(160, 120, 26, 26), 14)
                    else -> pill(Color.argb(150, 38, 44, 54), 14)
                }
                setPadding(dp(14), dp(9), dp(14), dp(9))
                minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, dp(44))
                    .apply { setMargins(dp(3), 0, dp(3), 0) }
                setOnClickListener { if (!busy) fn() }
            }
            reviewToolBtns[key] = b
            row.addView(b)
        }
        val row1 = toolRow()
        tool(row1, "crop", "✂ تعديل القص", prominent = true) { openCropEditor() }
        tool(row1, "rotate", "⟳ تدوير") { editReview("rotate") }
        tool(row1, "retake", "↺ إعادة تصوير") { retakeReviewPage() }
        tool(row1, "dewarp", "▤ فك انحناء") { editReview("dewarp") }
        tool(row1, "erase", "✦ محو ذكي") { openEraseSelector() }
        tool(row1, "delete", "🗑 حذف", danger = true) { deleteReviewPage() }
        val row2 = toolRow()
        tool(row2, "original", "الأصل") { editReview("original") }
        tool(row2, "magic", "✨ تحسين") { editReview("magic") }
        tool(row2, "bw", "أبيض وأسود") { editReview("bw") }
        tool(row2, "shadow", "☀ ظل ذكي AI") { editReview("shadow") }
        tool(row2, "ocr", "T OCR") { runReviewOcr() }
        tool(row2, "excel", "▦ جدول Excel") { runReviewExcel() }
        tool(row2, "mrz", "▭ MRZ") { runReviewMrz() }

        overlay.addView(col)
        overlay.addView(buildCropOverlay())
        overlay.addView(buildEraseOverlay())

        // Busy veil above everything in review (the camera progress bar
        // sits under this overlay, so review needs its own).
        reviewBusyOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(150, 8, 10, 14))
            visibility = View.GONE
            isClickable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val busyCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER)
        }
        busyCol.addView(ProgressBar(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
        })
        reviewBusyText = label("جارٍ المعالجة…", 15f, Color.WHITE, true).apply {
            setPadding(0, dp(12), 0, 0)
        }
        busyCol.addView(reviewBusyText)
        reviewBusyOverlay.addView(busyCol)
        overlay.addView(reviewBusyOverlay)
        return overlay
    }

    private fun setReviewBusy(on: Boolean, text: String = "جارٍ المعالجة…") {
        busy = on
        if (::reviewBusyOverlay.isInitialized) {
            reviewBusyText.text = text
            reviewBusyOverlay.visibility = if (on) View.VISIBLE else View.GONE
            if (on) reviewBusyOverlay.bringToFront()
        }
        progress.visibility = if (on) View.VISIBLE else View.GONE
    }

    /** Active-state paint for filter / dewarp tools in review. */
    private fun refreshReviewTools() {
        val page = pages.getOrNull(reviewIndex) ?: return
        for (key in listOf("original", "magic", "bw", "shadow")) {
            val b = reviewToolBtns[key] ?: continue
            b.background = if (page.filter == key) pill(TEAL_DARK, 14)
                else pill(Color.argb(150, 38, 44, 54), 14)
        }
        reviewToolBtns["dewarp"]?.background =
            if (page.dewarped) pill(TEAL_DARK, 14)
            else pill(Color.argb(150, 38, 44, 54), 14)
    }

    private fun deleteReviewPage() {
        if (reviewIndex !in pages.indices) return
        pages.removeAt(reviewIndex)
        if (pages.isEmpty()) reviewOverlay.visibility = View.GONE
        else openReview(minOf(reviewIndex, pages.size - 1))
        refreshUi()
    }

    /** Retake: drop this page and go straight back to the camera. */
    private fun retakeReviewPage() {
        if (reviewIndex !in pages.indices) return
        pages.removeAt(reviewIndex)
        reviewOverlay.visibility = View.GONE
        resetTracking()
        refreshUi()
        setStatus("search", guideForMode(), force = true)
        toast("اتحذفت الصفحة — صوّرها تاني")
    }

    // ---------- crop editor (native, on the full original) ----------

    private fun buildCropOverlay(): FrameLayout {
        cropOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(12, 14, 18))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(38), dp(14), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        col.addView(label("✂ تعديل القص", 19f, Color.WHITE, true))
        col.addView(label("اسحب الزوايا الأربع على الصورة الأصلية الكاملة", 12f,
            Color.argb(190, 255, 255, 255)).apply { setPadding(0, dp(4), 0, dp(6)) })
        cropView = CropEditorView(this)
        col.addView(cropView.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        fun btn(text: String, prominent: Boolean = false, fn: () -> Unit): Button =
            chip(text) { if (!busy) fn() }.apply {
                if (prominent) background = pill(TEAL_DARK)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(dp(3), 0, dp(3), 0) }
                row.addView(this)
            }
        btn("إلغاء") { cropOverlay.visibility = View.GONE }
        btn("إطار كامل") {
            cropView.setCorners(floatArrayOf(0.001f, 0.001f, 0.999f, 0.001f,
                0.999f, 0.999f, 0.001f, 0.999f))
        }
        btn("كشف تلقائي") { autoDetectCrop() }
        btn("✓ تطبيق القص", prominent = true) { applyCropEdit() }
        col.addView(row)
        cropOverlay.addView(col)
        return cropOverlay
    }

    private fun openCropEditor() {
        val page = pages.getOrNull(reviewIndex) ?: return
        try {
            val bmp = ScanProcessing.loadBitmap(page.originalPath, 1600)
            cropView.setImage(bmp, page.corners)
            cropOverlay.visibility = View.VISIBLE
            cropOverlay.bringToFront()
        } catch (t: Throwable) {
            toast("تعذر فتح الصورة الأصلية لتعديل القص")
        }
    }

    /** Auto re-detect: AI cascade first, classical detector as fallback. */
    private fun autoDetectCrop() {
        val page = pages.getOrNull(reviewIndex) ?: return
        setReviewBusy(true, "جارٍ الكشف التلقائي عن الزوايا…")
        executor.execute {
            var found: FloatArray? = null
            try {
                AiDocumentDetector.init(this)
                val sample = ScanProcessing.loadBitmap(page.originalPath, 900)
                val ai = try { AiDocumentDetector.detectFinal(sample) }
                    catch (t: Throwable) { null }
                sample.recycle()
                if (ai != null && ai.detected) found = ai.quad
            } catch (t: Throwable) { /* classical fallback below */ }
            if (found == null) {
                try {
                    val (quad, detected) = ScanProcessing.detectCorners(page.originalPath)
                    if (detected) found = quad
                } catch (t: Throwable) { /* keep current corners */ }
            }
            val result = found
            runOnUiThread {
                setReviewBusy(false)
                if (result != null && result.size == 8) {
                    cropView.setCorners(result)
                    toast("تم الكشف — عدّل الزوايا لو محتاج وبعدين طبّق")
                } else {
                    toast("الكشف التلقائي مقدرش يحدد الورقة — عدّل الزوايا يدويًا")
                }
            }
        }
    }

    /**
     * Apply the edited corners: perspective-crop from the full-resolution
     * original, then replay rotation → dewarp → erases → filter so no
     * earlier edit is lost. Cancel never reaches here and changes nothing.
     */
    private fun applyCropEdit() {
        val page = pages.getOrNull(reviewIndex) ?: return
        val newCorners = cropView.cornersCopy()
        setReviewBusy(true, "جارٍ تطبيق القص…")
        executor.execute {
            try {
                var base = ScanProcessing.perspectiveCrop(
                    this, page.originalPath, newCorners)
                check(base != page.originalPath) { "زوايا غير صالحة" }
                // Same orientation bake as capture, so re-applying the
                // same corners never flips the page upside down.
                val captureModeOfPage = modes.firstOrNull { it.key == page.mode }
                    ?.captureMode ?: "document"
                ScanProcessing.bakeOrientation(this, File(base),
                    captureModeOfPage == "document" || captureModeOfPage == "id" ||
                        captureModeOfPage == "passport")
                if (page.rotation % 360 != 0) {
                    base = ScanProcessing.rotateFile(this, base, page.rotation)
                }
                if (page.dewarped) {
                    base = dewarpFile(base) ?: base
                }
                if (page.eraseRects.isNotEmpty()) {
                    base = eraseFile(base, page.eraseRects) ?: base
                }
                page.corners = newCorners
                page.basePath = base
                page.path = applyFilterLayer(page)
                runOnUiThread {
                    setReviewBusy(false)
                    cropOverlay.visibility = View.GONE
                    openReview(reviewIndex); refreshUi()
                    toast("اتطبق القص الجديد ✓")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setReviewBusy(false)
                    toast("تعذر تطبيق القص: ${t.message ?: "حاول تاني"}")
                }
            }
        }
    }

    // ---------- magic erase selector ----------

    private fun buildEraseOverlay(): FrameLayout {
        eraseOverlay = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(12, 14, 18))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(38), dp(14), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        col.addView(label("✦ محو ذكي", 19f, Color.WHITE, true))
        col.addView(label("اسحب مستطيل فوق الختم أو التوقيع أو الظل اللي عايز تمسحه",
            12f, Color.argb(190, 255, 255, 255)).apply { setPadding(0, dp(4), 0, dp(6)) })
        eraseView = EraseSelectView(this)
        eraseView.onRectChanged = { rect ->
            eraseApplyBtn.isEnabled = rect != null
            eraseApplyBtn.alpha = if (rect != null) 1f else 0.45f
        }
        col.addView(eraseView.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(10), 0, 0)
        }
        row.addView(chip("إلغاء") {
            if (!busy) eraseOverlay.visibility = View.GONE
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(dp(3), 0, dp(3), 0) }
        })
        eraseApplyBtn = chip("✓ مسح المنطقة") { if (!busy) applyErase() }.apply {
            background = pill(TEAL_DARK)
            isEnabled = false; alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { setMargins(dp(3), 0, dp(3), 0) }
        }
        row.addView(eraseApplyBtn)
        col.addView(row)
        eraseOverlay.addView(col)
        return eraseOverlay
    }

    private fun openEraseSelector() {
        val page = pages.getOrNull(reviewIndex) ?: return
        try {
            eraseView.setImage(ScanProcessing.loadBitmap(page.path, 1600))
            eraseOverlay.visibility = View.VISIBLE
            eraseOverlay.bringToFront()
        } catch (t: Throwable) {
            toast("تعذر فتح الصفحة للمحو")
        }
    }

    private fun applyErase() {
        val page = pages.getOrNull(reviewIndex) ?: return
        val rect = eraseView.selectedRect() ?: run {
            toast("اسحب مستطيل على المنطقة الأول"); return
        }
        setReviewBusy(true, "جارٍ المحو الذكي…")
        executor.execute {
            try {
                val out = eraseFile(page.basePath, listOf(rect))
                    ?: throw IllegalStateException("المحو مقدرش يرمم المنطقة دي")
                page.basePath = out
                page.eraseRects.add(rect)
                page.path = applyFilterLayer(page)
                runOnUiThread {
                    setReviewBusy(false)
                    eraseOverlay.visibility = View.GONE
                    openReview(reviewIndex); refreshUi()
                    toast("اتمسحت المنطقة ✓")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setReviewBusy(false)
                    toast("تعذر المحو: ${t.message ?: "حاول تاني"}")
                }
            }
        }
    }

    // ---------- shared page pipeline helpers (background thread) ----------

    /** Filter layer over basePath; shadow = GCDRNet AI, classical fallback. */
    private fun applyFilterLayer(page: Page): String = when (page.filter) {
        "original" -> page.basePath
        "magic", "bw" -> ScanProcessing.filterFile(this, page.basePath, page.filter)
        "shadow" -> {
            var out: String? = null
            try {
                GcdrShadow.init(this)
                val src = ScanProcessing.loadBitmap(page.basePath)
                val enhanced = try { GcdrShadow.enhance(src, 1f) }
                    catch (t: Throwable) { null }
                if (enhanced != null) {
                    out = ScanProcessing.saveBitmap(this, enhanced, "aishadow")
                    enhanced.recycle()
                }
                src.recycle()
            } catch (t: Throwable) { out = null }
            // Classical magic (shadow-normalising) fallback, never a crash.
            out ?: ScanProcessing.filterFile(this, page.basePath, "magic")
        }
        else -> page.basePath
    }

    /** Dewarp one file; null when the model is unavailable/fails. */
    private fun dewarpFile(path: String): String? = try {
        AiDewarp.init(this)
        val src = ScanProcessing.loadBitmap(path, AiDewarp.MAX_WORK_DIM, AiDewarp.MAX_WORK_PIXELS)
        val out = try { AiDewarp.dewarp(this, src) } catch (t: Throwable) {
            android.util.Log.w("AiDewarp", "scanner dewarp failed: ${t.message}")
            null
        }
        if (out == null) {
            src.recycle(); null
        } else {
            val saved = ScanProcessing.saveBitmap(this, out, "dewarp")
            out.recycle(); src.recycle()
            saved
        }
    } catch (t: Throwable) { null }

    /** Erase normalized rects from one file; null on failure. */
    private fun eraseFile(path: String, rects: List<FloatArray>): String? = try {
        val src = ScanProcessing.loadBitmap(path)
        val out = try { MagicEraser.eraseRects(src, rects) }
            catch (t: Throwable) { null }
        if (out == null) {
            src.recycle(); null
        } else {
            val saved = ScanProcessing.saveBitmap(this, out, "erased")
            out.recycle(); src.recycle()
            saved
        }
    } catch (t: Throwable) { null }

    // ---------- OCR / Excel / MRZ from review ----------

    private fun showTextDialog(title: String, text: String) {
        val tv = TextView(this).apply {
            this.text = text
            textSize = 15f
            setTextIsSelectable(true)
            typeface = font
            setPadding(dp(20), dp(14), dp(20), dp(14))
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("نسخ النص") { _, _ ->
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE)
                        as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(title, text))
                    toast("اتنسخ النص ✓")
                } catch (t: Throwable) { toast("تعذر النسخ") }
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun runReviewOcr() {
        val page = pages.getOrNull(reviewIndex) ?: return
        setReviewBusy(true, "جارٍ استخراج النص OCR…")
        executor.execute {
            var text: String? = null
            try {
                PpOcrEngine.init(this)
                val bmp = ScanProcessing.loadBitmap(page.path, 2600)
                text = try { PpOcrEngine.ocr(bmp, "ara+eng") }
                    catch (t: Throwable) { null }
                bmp.recycle()
            } catch (t: Throwable) { text = null }
            val result = text?.trim().orEmpty()
            runOnUiThread {
                setReviewBusy(false)
                if (result.isEmpty()) {
                    toast("OCR مقدرش يقرأ نص واضح من الصفحة دي")
                } else {
                    showTextDialog("النص المستخرج — صفحة ${reviewIndex + 1}", result)
                }
            }
        }
    }

    private fun runReviewExcel() {
        val page = pages.getOrNull(reviewIndex) ?: return
        setReviewBusy(true, "جارٍ استخراج الجدول إلى Excel…")
        executor.execute {
            var xlsx: File? = null
            var info = ""
            try {
                TableEngine.init(this)
                PpOcrEngine.init(this)
                val bmp = ScanProcessing.loadBitmap(page.path, 2600)
                val result = TableEngine.extract(bmp, "ara+eng")
                bmp.recycle()
                if (result.found) {
                    val dir = File(cacheDir, "exports").apply { mkdirs() }
                    val out = File(dir, "table_page${reviewIndex + 1}_" +
                        "${System.currentTimeMillis()}.xlsx")
                    if (ExcelExport.writeXlsx(out,
                            TableEngine.toExcelCells(result),
                            "صفحة ${reviewIndex + 1}", result.rtl)) {
                        xlsx = out
                        info = "${result.rows} صف × ${result.cols} عمود"
                    }
                }
            } catch (t: Throwable) { xlsx = null }
            val file = xlsx
            runOnUiThread {
                setReviewBusy(false)
                if (file == null) {
                    toast("ملقيتش جدول واضح في الصفحة دي")
                } else {
                    shareXlsx(file, info)
                }
            }
        }
    }

    private fun shareXlsx(file: File, info: String) {
        try {
            val uri = FileProvider.getUriForFile(
                this, "com.scanmaster.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/vnd.openxmlformats-officedocument" +
                    ".spreadsheetml.sheet"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, "جدول Excel — Advanced Cam Scan")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent,
                "مشاركة جدول Excel ($info)"))
        } catch (t: Throwable) {
            toast("اتعمل ملف Excel بس تعذرت مشاركته: ${t.message ?: ""}")
        }
    }

    private fun runReviewMrz() {
        val page = pages.getOrNull(reviewIndex) ?: return
        setReviewBusy(true, "جارٍ قراءة MRZ…")
        executor.execute {
            var best: MrzParser.Result? = null
            try {
                PpOcrEngine.init(this)
                val bmp = ScanProcessing.loadBitmap(page.path, 2600)
                fun parseBmp(b: Bitmap): MrzParser.Result =
                    MrzParser.parse(
                        try { PpOcrEngine.ocr(b, "eng") ?: "" }
                        catch (t: Throwable) { "" })
                best = parseBmp(bmp)
                if (best?.valid != true) {
                    try {
                        val stripH = (bmp.height * 0.42f).toInt().coerceAtLeast(1)
                        val strip = Bitmap.createBitmap(
                            bmp, 0, bmp.height - stripH, bmp.width, stripH)
                        val retry = parseBmp(strip)
                        strip.recycle()
                        if (retry.valid || retry.score > (best?.score ?: -1)) {
                            best = retry
                        }
                    } catch (t: Throwable) { /* keep first parse */ }
                }
                bmp.recycle()
            } catch (t: Throwable) { /* best stays as-is */ }
            val r = best
            runOnUiThread {
                setReviewBusy(false)
                if (r == null || !r.found) {
                    toast("ملقيتش MRZ واضح — صوّر صفحة البيانات مستوية وبدون لمعة")
                } else {
                    showTextDialog("بيانات MRZ (${r.format})", mrzSummary(r))
                }
            }
        }
    }

    private fun mrzSummary(r: MrzParser.Result): String {
        fun line(label: String, value: String): String =
            if (value.isBlank()) "" else "$label: $value\n"
        val sb = StringBuilder()
        sb.append(if (r.valid) "✓ أرقام التحقق سليمة\n"
            else "⚠ أرقام التحقق مش مكتملة — راجع البيانات\n")
        sb.append(line("النوع", r.documentType))
        sb.append(line("الدولة المصدرة", r.issuingCountry))
        sb.append(line("الاسم", listOf(r.givenNames, r.surname)
            .filter { it.isNotBlank() }.joinToString(" ")))
        sb.append(line("رقم المستند", r.documentNumber))
        sb.append(line("الجنسية", r.nationality))
        sb.append(line("تاريخ الميلاد",
            r.dateOfBirthIso.ifBlank { r.dateOfBirth }))
        sb.append(line("النوع (ذكر/أنثى)", r.sex))
        sb.append(line("تاريخ الانتهاء",
            r.expiryDateIso.ifBlank { r.expiryDate }))
        sb.append(line("بيانات إضافية", r.optionalData))
        if (r.correctedLines.isNotEmpty()) {
            sb.append("\nسطور MRZ:\n")
            r.correctedLines.forEach { sb.append(it).append("\n") }
        }
        return sb.toString().trim()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun guideForMode(): String = when {
        uiMode == "id" && pages.size == 1 -> "تمام، دلوقتي صوّر ظهر البطاقة"
        uiMode == "id" && pages.size >= 2 -> "وجهي البطاقة جاهزين — اضغط إكمال"
        else -> modes.first { it.key == uiMode }.guide
    }

    private fun setMode(key: String) {
        if (key == uiMode) return
        uiMode = key
        qrDone = false
        resetTracking()
        refreshUi()
        setStatus("search", guideForMode(), force = true)
        guideView.invalidate()
    }

    private fun resetTracking() {
        detectedQuad = null; smoothedQuad = null
        pendingJump = null; pendingJumpCount = 0
        missCount = 0; stableCount = 0; stableSince = 0L
        needQuadReset = false
    }

    private fun onClose() {
        if (pages.isEmpty()) {
            setResult(Activity.RESULT_CANCELED)
            finishClean()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("عندك ${pages.size} صفحة ممسوحة")
            .setMessage("تحفظهم ولا تتجاهلهم؟")
            .setPositiveButton("حفظ وإكمال") { _, _ -> finishWithPages() }
            .setNegativeButton("تجاهل") { _, _ ->
                setResult(Activity.RESULT_CANCELED); finishClean()
            }
            .setNeutralButton("إلغاء", null)
            .show()
    }

    private fun showOverflow(anchor: View) {
        val menu = PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, "التقاط تلقائي").apply {
            isCheckable = true; isChecked = autoCapture
        }
        menu.menu.add(0, 2, 1, "شبكة التوجيه").apply {
            isCheckable = true; isChecked = gridOn
        }
        menu.menu.add(0, 3, 2, "الفلاش").apply {
            isCheckable = true; isChecked = torchOn
        }
        menu.menu.add(0, 4, 3, "تحسين تلقائي").apply {
            isCheckable = true; isChecked = enhance
        }
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> { autoCapture = !autoCapture; stableCount = 0 }
                2 -> { gridOn = !gridOn; guideView.invalidate() }
                3 -> toggleFlash()
                4 -> { enhance = !enhance; refreshUi() }
            }
            true
        }
        menu.show()
    }

    /** Detection state pill: searching / move closer / move back / hold / ready. */
    private fun setStatus(state: String, text: String, force: Boolean = false) {
        detectionState = state
        if (!force && text == lastStatusText) return
        lastStatusText = text
        runOnUiThread {
            statusPill.text = text
            statusPill.background = when (state) {
                "ready", "confident" -> pill(TEAL_DARK)
                "weak", "out", "far" -> pill(Color.rgb(180, 83, 9))
                else -> pill(Color.argb(140, 10, 14, 24))
            }
        }
    }

    private fun refreshUi() {
        flashBtn.background = if (torchOn) pill(Color.rgb(217, 164, 32))
            else pill(Color.argb(90, 10, 14, 20))
        enhanceBtn.background = if (enhance) pill(TEAL_DARK)
            else pill(Color.argb(90, 10, 14, 20))
        hdBtn.background = if (hd) pill(TEAL_DARK)
            else pill(Color.argb(90, 10, 14, 20))
        hdBtn.text = if (hd) "HD" else "SD"
        singleBtn.background = if (!batch) pill(TEAL) else pill(Color.TRANSPARENT)
        singleBtn.setTextColor(if (!batch) Color.WHITE else Color.argb(200, 255, 255, 255))
        batchBtn.background = if (batch) pill(TEAL) else pill(Color.TRANSPARENT)
        batchBtn.setTextColor(if (batch) Color.WHITE else Color.argb(200, 255, 255, 255))
        for ((key, btn) in modeButtons) {
            val selected = key == uiMode
            btn.background = if (selected) pill(Color.argb(46, 0, 196, 154))
                else pill(Color.TRANSPARENT)
            btn.setTextColor(if (selected) TEAL_LIGHT else Color.argb(215, 255, 255, 255))
        }
        if (pages.isEmpty()) {
            batchBar.visibility = View.GONE
        } else {
            batchBar.visibility = View.VISIBLE
            batchCount.text = pages.size.toString()
            batchThumb.setImageBitmap(thumbBitmap(pages.last().path))
        }
    }

    private fun thumbBitmap(path: String): Bitmap? = try {
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        BitmapFactory.decodeFile(path, opts)
    } catch (e: Exception) { null }

    private fun undoLastPage() {
        if (pages.isEmpty()) return
        pages.removeAt(pages.size - 1)
        refreshUi()
        toast(if (pages.isEmpty()) "اتحذفت آخر صفحة" else "اتحذفت — باقي ${pages.size} صفحة")
    }

    private fun showError(message: String) {
        runOnUiThread {
            errorText.text = message
            errorOverlay.visibility = View.VISIBLE
        }
    }

    /** Tap to focus + pinch zoom on the preview. */
    private fun installTouchControls() {
        val scaleDetector = ScaleGestureDetector(this,
            object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                override fun onScale(detector: ScaleGestureDetector): Boolean {
                    val cam = camera ?: return false
                    val state = cam.cameraInfo.zoomState.value ?: return false
                    val ratio = (state.zoomRatio * detector.scaleFactor)
                        .coerceIn(state.minZoomRatio, state.maxZoomRatio)
                    cam.cameraControl.setZoomRatio(ratio)
                    return true
                }
            })
        var downAt = 0L; var downX = 0f; var downY = 0f
        previewView.setOnTouchListener { _, event ->
            scaleDetector.onTouchEvent(event)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downAt = event.eventTime; downX = event.x; downY = event.y
                }
                MotionEvent.ACTION_UP -> {
                    val quick = event.eventTime - downAt < 280
                    val still = abs(event.x - downX) < dp(24) && abs(event.y - downY) < dp(24)
                    if (quick && still && !scaleDetector.isInProgress) {
                        try {
                            val point = previewView.meteringPointFactory
                                .createPoint(event.x, event.y)
                            val action = FocusMeteringAction.Builder(point)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                            camera?.cameraControl?.startFocusAndMetering(action)
                        } catch (e: Exception) { /* focus is best-effort */ }
                    }
                }
            }
            true
        }
    }

    private fun displayRotation(): Int =
        try { windowManager.defaultDisplay.rotation } catch (e: Exception) { Surface.ROTATION_0 }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_16_9)
                    .setTargetRotation(displayRotation()).build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(
                        if (hd) ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                        else ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetRotation(displayRotation())
                    .setJpegQuality(if (hd) 97 else 88)
                    .setFlashMode(if (torchOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_16_9)
                    .setTargetRotation(displayRotation())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { proxy ->
                    try {
                        if (captureMode == "qr") analyzeQr(proxy) else analyzeDocument(proxy)
                    } catch (e: Exception) {
                        qrBusy.set(false)
                    } finally {
                        proxy.close()
                    }
                }
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    this, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture, analysis)
                camera?.cameraControl?.enableTorch(torchOn)
                errorOverlay.visibility = View.GONE
            } catch (e: Exception) {
                showError("تعذر تشغيل الكاميرا:\n${e.message ?: e.javaClass.simpleName}\nجرّب إعادة المحاولة أو اقفل أي تطبيق بيستخدم الكاميرا")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeQr(proxy: androidx.camera.core.ImageProxy) {
        if (qrDone || !qrBusy.compareAndSet(false, true)) return
        try {
            val media = proxy.image ?: return
            val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
            val scanner = barcodeScanner ?: BarcodeScanning.getClient(
                BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
            ).also { barcodeScanner = it }
            val codes = Tasks.await(scanner.process(input), 10, TimeUnit.SECONDS)
            val value = codes.firstOrNull()?.rawValue
            if (!value.isNullOrEmpty()) {
                qrDone = true
                runOnUiThread { finishWithQr(value) }
            }
        } finally {
            qrBusy.set(false)
        }
    }

    private fun analyzeDocument(proxy: androidx.camera.core.ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastAnalysisAt < analysisIntervalMs || busy ||
            reviewOverlay.visibility == View.VISIBLE) return
        lastAnalysisAt = now
        val startedAt = System.nanoTime()
        try {
            // Sample inside cropRect (what the preview actually shows) and
            // convert YUV to RGB: grayscale threw away colour, so the white
            // -paper mask also matched a bright laptop screen.
            val crop = proxy.cropRect
            val w = crop.width(); val h = crop.height()
            val step = maxOf(1, maxOf(w, h) / 440)
            val sw = w / step; val sh = h / step
            val pixels = IntArray(sw * sh)
            val yPlane = proxy.planes[0]; val uPlane = proxy.planes[1]; val vPlane = proxy.planes[2]
            fun planeByte(plane: androidx.camera.core.ImageProxy.PlaneProxy, x: Int, y: Int): Int {
                val idx = y * plane.rowStride + x * plane.pixelStride
                return if (idx in 0 until plane.buffer.capacity())
                    plane.buffer.get(idx).toInt() and 0xFF else 128
            }
            for (y in 0 until sh) for (x in 0 until sw) {
                val sx = crop.left + x * step; val sy = crop.top + y * step
                val yv = planeByte(yPlane, sx, sy)
                val uv = planeByte(uPlane, sx / 2, sy / 2) - 128
                val vv = planeByte(vPlane, sx / 2, sy / 2) - 128
                val r = (yv + 1.402f * vv).toInt().coerceIn(0, 255)
                val g = (yv - 0.344f * uv - 0.714f * vv).toInt().coerceIn(0, 255)
                val b = (yv + 1.772f * uv).toInt().coerceIn(0, 255)
                pixels[y * sw + x] = Color.rgb(r, g, b)
            }
            var bmp = Bitmap.createBitmap(pixels, sw, sh, Bitmap.Config.ARGB_8888)
            val rot = proxy.imageInfo.rotationDegrees
            if (rot != 0) {
                val m = Matrix().apply { postRotate(rot.toFloat()) }
                val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                bmp.recycle(); bmp = rotated
            }
            analysisAspect = bmp.width.toFloat() / bmp.height.toFloat()
            // Prior quad biases scoring toward the page already being tracked,
            // which keeps the outline glued to it over patterned backgrounds
            // and keyboards instead of hopping to a neighbouring rectangle.
            val result = DocumentDetector.detect(bmp, 440, smoothedQuad)
            bmp.recycle()
            detectedConfidence = result.confidence

            if (!result.detected) {
                missCount++
                // Ride through 1-2 missed frames (motion blur) holding the
                // last outline instead of flickering it off and on.
                if (missCount <= 2 && smoothedQuad != null) return
                resetTracking()
                setStatus("search", guideForMode())
                runOnUiThread { guideView.invalidate() }
                return
            }
            missCount = 0
            val rawQuad = result.quad
            val prev = smoothedQuad
            val rawMovement = if (prev == null) 1f else maxDiff(rawQuad, prev)
            val quad = smoothQuad(rawQuad, prev, rawMovement, result.confidence)
            detectedQuad = quad
            smoothedQuad = quad
            if (needQuadReset && rawMovement > 0.08f) needQuadReset = false
            if (prev != null && rawMovement < 0.02f) {
                if (stableCount == 0) stableSince = now
                stableCount++
            } else {
                stableCount = 0; stableSince = 0L
            }
            val insideGuide = quadInsideGuide(quad)
            var area2 = 0f
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                area2 += quad[i * 2] * quad[j * 2 + 1] - quad[j * 2] * quad[i * 2 + 1]
            }
            val quadArea = abs(area2) / 2f
            when {
                !insideGuide -> setStatus("out", "بعّد الموبايل شوية")
                quadArea < 0.16f -> setStatus("far", "قرّب من المستند")
                detectedConfidence < 0.62f -> setStatus("weak", "ثبّت وحسّن الإضاءة")
                stableCount >= 3 -> setStatus("ready", "جاهز ✓")
                else -> setStatus("confident", "ثبّت لحظة…")
            }
            runOnUiThread { guideView.invalidate() }
            if (autoCapture && insideGuide && detectedConfidence >= 0.62f &&
                !needQuadReset && stableCount >= 4 && now - stableSince > 450 &&
                now - lastAutoAt > 2500) {
                lastAutoAt = now; needQuadReset = true; stableCount = 0
                runOnUiThread { toast("ثبات المستند — التقاط تلقائي"); capture() }
            }
        } catch (e: Exception) { /* keep preview running */ } finally {
            // Adaptive analysis rate: run as fast as the detector allows
            // (target ~11-14 fps) without ever queueing frames behind it.
            val tookMs = (System.nanoTime() - startedAt) / 1_000_000
            analysisIntervalMs = (tookMs * 0.45f).toLong().coerceIn(66L, 150L)
        }
    }

    private fun maxDiff(a: FloatArray, b: FloatArray): Float =
        (0 until 8).maxOf { abs(a[it] - b[it]) }

    /**
     * Adaptive temporal smoothing: fast response while the phone/page is
     * moving, heavy smoothing once still, and one-frame jump rejection — a
     * sudden large jump is only trusted when the next frame confirms it,
     * which kills false detections on keyboards and patterned desks.
     */
    private fun smoothQuad(
        raw: FloatArray, prev: FloatArray?, movement: Float, confidence: Float
    ): FloatArray {
        if (prev == null) {
            pendingJump = null; pendingJumpCount = 0
            return raw
        }
        if (movement > 0.18f) {
            val pending = pendingJump
            if (pending != null && maxDiff(raw, pending) < 0.06f) {
                pendingJumpCount++
            } else {
                pendingJump = raw.copyOf(); pendingJumpCount = 1
            }
            if (pendingJumpCount < 2) return prev // hold, unconfirmed jump
            pendingJump = null; pendingJumpCount = 0
            return FloatArray(8) { prev[it] + (raw[it] - prev[it]) * 0.85f }
        }
        pendingJump = null; pendingJumpCount = 0
        var alpha = when {
            movement < 0.008f -> 0.22f
            movement < 0.02f -> 0.38f
            movement < 0.05f -> 0.58f
            movement < 0.10f -> 0.78f
            else -> 0.90f
        }
        alpha *= 0.7f + 0.3f * confidence.coerceIn(0f, 1f)
        return FloatArray(8) { prev[it] + (raw[it] - prev[it]) * alpha }
    }

    /**
     * Map a normalized analysis-frame point to GuideView pixels.
     * PreviewView FILL_CENTER scales the frame to cover the view and crops
     * the overflow; drawing normalized*width/height would stretch and shift
     * the outline away from the real page.
     */
    private fun analysisToView(nx: Float, ny: Float, viewW: Int, viewH: Int): FloatArray {
        val scale = maxOf(viewW.toFloat(), viewH.toFloat() * analysisAspect)
        val dispW = scale; val dispH = scale / analysisAspect
        val offX = (viewW - dispW) / 2f; val offY = (viewH - dispH) / 2f
        return floatArrayOf(offX + nx * dispW, offY + ny * dispH)
    }

    private fun quadInsideGuide(q: FloatArray): Boolean {
        val vw = guideView.width; val vh = guideView.height
        if (vw == 0 || vh == 0) return false
        // ID/passport must fit their fixed frame. Document/book have no
        // fixed box: the page only has to be fully inside the actual
        // preview, so "move back" shows only when a corner is really cut
        // off by the preview edge — not merely below an arbitrary line
        // while the whole page is visible.
        val fixed = captureMode == "id" || captureMode == "passport"
        val top = if (fixed) 0.06f else 0.015f
        val bottom = if (fixed) 0.56f else 0.985f
        val side = if (fixed) 0.015f else 0.004f
        for (i in 0 until 4) {
            val p = analysisToView(q[i * 2], q[i * 2 + 1], vw, vh)
            if (p[0] < vw * side || p[0] > vw * (1f - side) ||
                p[1] < vh * top || p[1] > vh * bottom) return false
        }
        return true
    }

    private fun toggleFlash() {
        val cam = camera
        if (cam == null) {
            toast("الكاميرا لسه بتجهز")
            return
        }
        if (!cam.cameraInfo.hasFlashUnit()) {
            toast("الجهاز ده مفيهوش فلاش")
            torchOn = false
            refreshUi()
            return
        }
        torchOn = !torchOn
        cam.cameraControl.enableTorch(torchOn)
        imageCapture?.flashMode =
            if (torchOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF
        refreshUi()
    }

    private fun capture() {
        if (busy) return
        val capture = imageCapture
        if (capture == null || camera == null) {
            toast("الكاميرا لسه بتجهز، جرّب تاني بعد لحظة")
            startCamera()
            return
        }
        busy = true
        progress.visibility = View.VISIBLE
        capture.targetRotation = displayRotation()
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "cap_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        val modeAtCapture = uiMode
        val captureModeAtCapture = captureMode
        val enhanceAtCapture = enhance
        // Snapshot the live outline now: these corners drive the crop if
        // full-frame re-detection misses (patterned backgrounds).
        val liveQuadAtCapture = detectedQuad?.copyOf()
        val liveConfAtCapture = detectedConfidence
        val liveAspectAtCapture = analysisAspect
        capture.takePicture(options, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                try {
                    if (captureModeAtCapture == "qr") {
                        val value = decodeQrFile(file.absolutePath)
                        runOnUiThread {
                            busy = false; progress.visibility = View.GONE
                            if (value.isNotEmpty()) finishWithQr(value)
                            else toast("مش شايف كود واضح — قرّب وحاول تاني")
                        }
                        return
                    }
                    // Perspective crop on the full-resolution capture; the
                    // detector re-runs there so the crop is cleaner than the
                    // live outline. Enhance (if on) is a filter layer on top
                    // of the cropped basePath; originalPath is the full
                    // uncropped capture kept only for corner re-editing.
                    val processed = ScanProcessing.process(
                        this@ScannerActivity, file.absolutePath, captureModeAtCapture,
                        liveQuadAtCapture, liveConfAtCapture, liveAspectAtCapture)
                    val finalPath = if (enhanceAtCapture) {
                        ScanProcessing.filterFile(this@ScannerActivity, processed.path, "magic")
                    } else processed.path
                    runOnUiThread {
                        busy = false; progress.visibility = View.GONE
                        stableCount = 0; stableSince = 0L
                        pages.add(Page(finalPath, processed.originalPath,
                            processed.corners, processed.detected,
                            modeAtCapture, enhanceAtCapture,
                            basePath = processed.path,
                            filter = if (enhanceAtCapture) "magic" else "original"))
                        refreshUi()
                        when {
                            !processed.detected && captureModeAtCapture != "qr" -> {
                                toast("القص التلقائي مقدرش يحدد الورقة — راجع الصفحة وعدّل الزوايا أو أعد الالتقاط")
                                openReview(pages.size - 1)
                            }
                            captureModeAtCapture == "id" && pages.size >= 2 ->
                                openReview(pages.size - 1)
                            captureModeAtCapture == "id" ->
                                toast("تمام، دلوقتي صوّر ظهر البطاقة")
                            batch ->
                                toast("اتمسحت صفحة ${pages.size} — كمّل اللي بعدها")
                            else -> openReview(pages.size - 1)
                        }
                        if (captureModeAtCapture == "id") {
                            setStatus("search", guideForMode(), force = true)
                        }
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        busy = false; progress.visibility = View.GONE
                        toast("تعذر معالجة الصفحة: ${e.message}")
                    }
                }
            }
            override fun onError(exception: ImageCaptureException) {
                runOnUiThread {
                    busy = false; progress.visibility = View.GONE
                    showError("تعذر الالتقاط:\n${exception.message ?: exception.javaClass.simpleName}")
                }
            }
        })
    }

    private fun decodeQrFile(path: String): String {
        return try {
            val bmp = ScanProcessing.loadBitmap(path, 1600)
            val scanner = barcodeScanner ?: BarcodeScanning.getClient(
                BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
            ).also { barcodeScanner = it }
            val codes = Tasks.await(
                scanner.process(InputImage.fromBitmap(bmp, 0)), 15, TimeUnit.SECONDS)
            bmp.recycle()
            codes.firstOrNull()?.rawValue ?: ""
        } catch (e: Exception) { "" }
    }

    private fun openReview(index: Int) {
        if (index !in pages.indices) return
        reviewIndex = index
        reviewTitle.text = "مراجعة المسح (${index + 1} من ${pages.size})"
        reviewImage.setImageBitmap(
            try { ScanProcessing.loadBitmap(pages[index].path, 1600) }
            catch (t: Throwable) { BitmapFactory.decodeFile(pages[index].path) })
        reviewThumbs.removeAllViews()
        pages.forEachIndexed { i, page ->
            val wrap = FrameLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(68))
                    .apply { setMargins(dp(4), 0, dp(4), 0) }
                setOnClickListener { if (!busy) openReview(i) }
            }
            wrap.addView(ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT)
                setImageBitmap(thumbBitmap(page.path))
                alpha = if (i == index) 1f else 0.55f
                background = pillStroke(Color.argb(120, 255, 255, 255),
                    if (i == index) TEAL else Color.argb(90, 255, 255, 255), 8)
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(8).toFloat())
                    }
                }
            })
            // Page-number badge on every thumbnail.
            wrap.addView(label("${i + 1}", 11f, Color.WHITE, true).apply {
                background = pill(if (i == index) TEAL_DARK
                    else Color.argb(170, 20, 24, 30))
                setPadding(dp(6), dp(1), dp(6), dp(1))
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END)
            })
            reviewThumbs.addView(wrap)
        }
        refreshReviewTools()
        if (reviewOverlay.visibility != View.VISIBLE) {
            reviewOverlay.alpha = 0f
            reviewOverlay.visibility = View.VISIBLE
            reviewOverlay.animate().alpha(1f).setDuration(160).start()
        }
    }

    /**
     * Review edits are non-destructive layers: the crop (basePath) is the
     * base and the filter sits on top, so switching filters — including
     * the AI shadow filter and back to "original" — never cancels an
     * edited crop and never returns to the full uncropped capture.
     */
    private fun editReview(action: String) {
        val page = pages.getOrNull(reviewIndex) ?: return
        if (busy) return
        if (action == "dewarp" && page.dewarped) {
            toast("فك الانحناء مطبق على الصفحة دي بالفعل")
            return
        }
        setReviewBusy(true, when (action) {
            "rotate" -> "جارٍ التدوير…"
            "dewarp" -> "جارٍ فك انحناء الصفحة…"
            "shadow" -> "جارٍ إزالة الظل بالذكاء الاصطناعي…"
            else -> "جارٍ تطبيق الفلتر…"
        })
        executor.execute {
            try {
                when (action) {
                    "rotate" -> {
                        page.basePath = ScanProcessing.rotateFile(this, page.basePath, 90)
                        page.rotation = (page.rotation + 90) % 360
                        // Erase rects live in final-page coordinates:
                        // rotate them too so a later re-crop replays the
                        // erase on the same spot. 90° CW: (x,y)->(1-y,x).
                        for (i in page.eraseRects.indices) {
                            val r = page.eraseRects[i]
                            page.eraseRects[i] = floatArrayOf(
                                1f - r[3], r[0], 1f - r[1], r[2])
                        }
                        page.path = applyFilterLayer(page)
                    }
                    "magic", "bw", "shadow" -> {
                        page.filter = action
                        page.path = applyFilterLayer(page)
                    }
                    "original" -> {
                        page.filter = "original"
                        page.path = page.basePath
                    }
                    "dewarp" -> {
                        val out = dewarpFile(page.basePath)
                            ?: throw IllegalStateException(
                                "فك الانحناء ما كملش المرة دي — الصفحة زي ما هي، جرّب تاني")
                        page.basePath = out
                        page.dewarped = true
                        page.path = applyFilterLayer(page)
                    }
                }
                runOnUiThread {
                    setReviewBusy(false)
                    openReview(reviewIndex); refreshUi()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    setReviewBusy(false)
                    toast("تعذر التعديل: ${t.message ?: "حاول تاني"}")
                }
            }
        }
    }

    /** Finish without slide/split transition flicker (v4.5). */
    private fun finishClean() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun pagesJson(): String {
        val arr = JSONArray()
        for (p in pages) {
            val obj = JSONObject()
            obj.put("path", p.path)
            obj.put("originalPath", p.originalPath)
            obj.put("basePath", p.basePath)
            obj.put("filter", p.filter)
            val corners = JSONArray()
            p.corners.forEach { corners.put(it.toDouble()) }
            obj.put("corners", corners)
            obj.put("detected", p.detected)
            // Added fields; the old ScanModule ignores unknown JSON keys.
            obj.put("mode", p.mode)
            obj.put("enhance", p.enhance)
            obj.put("rotation", p.rotation)
            obj.put("dewarped", p.dewarped)
            val rects = JSONArray()
            for (r in p.eraseRects) {
                val ra = JSONArray(); r.forEach { ra.put(it.toDouble()) }
                rects.put(ra)
            }
            obj.put("eraseRects", rects)
            arr.put(obj)
        }
        return arr.toString()
    }

    private fun resultIntent(action: String): Intent = Intent().apply {
        putExtra("action", action)
        putExtra("mode", uiMode)
        putExtra("captureMode", captureMode)
        putExtra("batch", batch)
        putExtra("enhance", enhance)
        putExtra("hd", hd)
        putExtra("pages", pagesJson())
    }

    private fun finishWithPages() {
        if (pages.isEmpty()) { toast("امسح صفحة الأول"); return }
        setResult(Activity.RESULT_OK, resultIntent("pages"))
        finishClean()
    }

    /**
     * Non-camera actions (all-features tools page, import images, import
     * files): close with a result so RN handles them. Any pages already
     * captured ride along in "pages" so nothing is lost.
     */
    private fun finishWithAction(action: String) {
        setResult(Activity.RESULT_OK, resultIntent(action))
        finishClean()
    }

    private fun finishWithQr(value: String) {
        setResult(Activity.RESULT_OK, resultIntent("qr").apply {
            putExtra("mode", "qr")
            putExtra("qr", value)
        })
        finishClean()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            busy -> { /* processing: ignore back until it finishes */ }
            ::cropOverlay.isInitialized &&
                cropOverlay.visibility == View.VISIBLE ->
                cropOverlay.visibility = View.GONE
            ::eraseOverlay.isInitialized &&
                eraseOverlay.visibility == View.VISIBLE ->
                eraseOverlay.visibility = View.GONE
            ::reviewOverlay.isInitialized &&
                reviewOverlay.visibility == View.VISIBLE -> {
                reviewOverlay.visibility = View.GONE
                refreshUi()
            }
            else -> onClose()
        }
    }

    override fun onDestroy() {
        try { camera?.cameraControl?.enableTorch(false) } catch (e: Exception) {}
        try { barcodeScanner?.close() } catch (e: Exception) {}
        executor.shutdown()
        analysisExecutor.shutdown()
        super.onDestroy()
    }

    /**
     * Manual corner editor over the full original capture. Corners are
     * normalized TL,TR,BR,BL. Dragging keeps the grab offset (no jump),
     * shows a magnifier, and only accepts convex, non-crossing quads with
     * sane area/edges — the shape can never invert while dragging.
     */
    private inner class CropEditorView(context: Context) : View(context) {
        private var bitmap: Bitmap? = null
        private var corners = floatArrayOf(
            0.05f, 0.05f, 0.95f, 0.05f, 0.95f, 0.95f, 0.05f, 0.95f)
        private var dragIndex = -1
        private var grabDx = 0f
        private var grabDy = 0f

        fun setImage(bmp: Bitmap, initial: FloatArray) {
            bitmap?.recycle()
            bitmap = bmp
            setCorners(initial)
        }

        fun setCorners(c: FloatArray) {
            if (c.size == 8) {
                corners = FloatArray(8) { c[it].coerceIn(0f, 1f) }
                if (!isValidQuad(corners)) {
                    corners = floatArrayOf(0.05f, 0.05f, 0.95f, 0.05f,
                        0.95f, 0.95f, 0.05f, 0.95f)
                }
            }
            invalidate()
        }

        fun cornersCopy(): FloatArray = corners.copyOf()

        /** Fit-center rect of the bitmap inside this view. */
        private fun imageRect(): RectF {
            val bmp = bitmap ?: return RectF(0f, 0f, width.toFloat(), height.toFloat())
            val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val w = bmp.width * scale; val h = bmp.height * scale
            val left = (width - w) / 2f; val top = (height - h) / 2f
            return RectF(left, top, left + w, top + h)
        }

        private fun toView(nx: Float, ny: Float, r: RectF): FloatArray =
            floatArrayOf(r.left + nx * r.width(), r.top + ny * r.height())

        private fun isValidQuad(q: FloatArray): Boolean {
            // Convex + consistent winding + minimum area and edge length.
            var sign = 0f
            var area2 = 0f
            for (i in 0 until 4) {
                val j = (i + 1) % 4; val k = (i + 2) % 4
                val ex1 = q[j * 2] - q[i * 2]; val ey1 = q[j * 2 + 1] - q[i * 2 + 1]
                val ex2 = q[k * 2] - q[j * 2]; val ey2 = q[k * 2 + 1] - q[j * 2 + 1]
                if (kotlin.math.hypot(ex1, ey1) < 0.05f) return false
                val cross = ex1 * ey2 - ey1 * ex2
                if (abs(cross) < 0.0008f) return false
                if (sign == 0f) sign = cross
                else if ((cross > 0f) != (sign > 0f)) return false
                area2 += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1]
            }
            return abs(area2) / 2f >= 0.02f
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val r = imageRect()
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    var best = -1; var bestDist = dp(52).toFloat()
                    for (i in 0 until 4) {
                        val p = toView(corners[i * 2], corners[i * 2 + 1], r)
                        val d = kotlin.math.hypot(event.x - p[0], event.y - p[1])
                        if (d < bestDist) { bestDist = d; best = i }
                    }
                    dragIndex = best
                    if (best >= 0) {
                        val p = toView(corners[best * 2], corners[best * 2 + 1], r)
                        // Grab offset: the corner stays exactly where it was
                        // relative to the finger — no jump on touch.
                        grabDx = p[0] - event.x; grabDy = p[1] - event.y
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                MotionEvent.ACTION_MOVE -> {
                    val i = dragIndex
                    if (i >= 0) {
                        val tx = ((event.x + grabDx - r.left) / r.width())
                            .coerceIn(0f, 1f)
                        val ty = ((event.y + grabDy - r.top) / r.height())
                            .coerceIn(0f, 1f)
                        val ox = corners[i * 2]; val oy = corners[i * 2 + 1]
                        // Walk as far toward the target as validity allows,
                        // so the handle slides along the safe boundary
                        // instead of freezing or crossing the shape.
                        var lo = 0f; var hi = 1f
                        repeat(14) {
                            val mid = (lo + hi) / 2f
                            val trial = corners.copyOf()
                            trial[i * 2] = ox + (tx - ox) * mid
                            trial[i * 2 + 1] = oy + (ty - oy) * mid
                            if (isValidQuad(trial)) lo = mid else hi = mid
                        }
                        if (lo > 0f) {
                            corners[i * 2] = ox + (tx - ox) * lo
                            corners[i * 2 + 1] = oy + (ty - oy) * lo
                        }
                        invalidate()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragIndex = -1
                    parent?.requestDisallowInterceptTouchEvent(false)
                    invalidate()
                }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = bitmap ?: return
            val r = imageRect()
            canvas.drawBitmap(bmp, null, r,
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            val pts = Array(4) { toView(corners[it * 2], corners[it * 2 + 1], r) }
            val quad = Path().apply {
                pts.forEachIndexed { i, p ->
                    if (i == 0) moveTo(p[0], p[1]) else lineTo(p[0], p[1])
                }
                close()
            }
            // Dim everything outside the crop quad.
            val dim = Path().apply {
                addRect(0f, 0f, width.toFloat(), height.toFloat(), Path.Direction.CW)
                addPath(quad)
                fillType = Path.FillType.EVEN_ODD
            }
            canvas.drawPath(dim, Paint().apply {
                color = Color.argb(140, 3, 6, 12); style = Paint.Style.FILL })
            canvas.drawPath(quad, Paint().apply {
                color = TEAL; style = Paint.Style.STROKE
                strokeWidth = dp(3).toFloat(); isAntiAlias = true
                strokeJoin = Paint.Join.ROUND })
            // Large handles: white ring, teal core, bigger while dragging.
            for (i in 0 until 4) {
                val active = i == dragIndex
                val radius = dp(if (active) 20 else 16).toFloat()
                canvas.drawCircle(pts[i][0], pts[i][1], radius, Paint().apply {
                    color = Color.WHITE; style = Paint.Style.FILL; isAntiAlias = true })
                canvas.drawCircle(pts[i][0], pts[i][1], radius * 0.62f, Paint().apply {
                    color = TEAL_DARK; style = Paint.Style.FILL; isAntiAlias = true })
            }
            if (dragIndex >= 0) drawMagnifier(canvas, bmp, r, pts[dragIndex])
        }

        /** 2.5x magnifier pinned to the top corner away from the finger. */
        private fun drawMagnifier(canvas: Canvas, bmp: Bitmap, r: RectF, focus: FloatArray) {
            val radius = dp(58).toFloat()
            val cx = if (focus[0] < width / 2f) width - radius - dp(14)
                else radius + dp(14).toFloat()
            val cy = radius + dp(14).toFloat()
            val zoom = 2.5f
            canvas.save()
            val clip = Path().apply {
                addCircle(cx, cy, radius, Path.Direction.CW)
            }
            canvas.clipPath(clip)
            canvas.drawColor(Color.BLACK)
            // Bitmap point under the corner, centred in the magnifier.
            val bx = (focus[0] - r.left) / r.width() * bmp.width
            val by = (focus[1] - r.top) / r.height() * bmp.height
            val scale = r.width() / bmp.width * zoom
            val dst = RectF(
                cx - bx * scale, cy - by * scale,
                cx + (bmp.width - bx) * scale, cy + (bmp.height - by) * scale)
            canvas.drawBitmap(bmp, null, dst,
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            canvas.restore()
            val ring = Paint().apply {
                color = TEAL; style = Paint.Style.STROKE
                strokeWidth = dp(3).toFloat(); isAntiAlias = true
            }
            canvas.drawCircle(cx, cy, radius, ring)
            // Crosshair at the exact corner position.
            val cross = Paint().apply {
                color = Color.rgb(255, 80, 80); style = Paint.Style.STROKE
                strokeWidth = dp(2).toFloat(); isAntiAlias = true
            }
            val arm = dp(14).toFloat()
            canvas.drawLine(cx - arm, cy, cx + arm, cy, cross)
            canvas.drawLine(cx, cy - arm, cx, cy + arm, cross)
        }
    }

    /**
     * Rectangle selector for the magic eraser over the displayed page.
     * Reports the selection in normalized page coordinates (0..1).
     */
    private inner class EraseSelectView(context: Context) : View(context) {
        var onRectChanged: ((FloatArray?) -> Unit)? = null
        private var bitmap: Bitmap? = null
        private var startX = -1f; private var startY = -1f
        private var curX = -1f; private var curY = -1f
        private var hasRect = false

        fun setImage(bmp: Bitmap) {
            bitmap?.recycle()
            bitmap = bmp
            hasRect = false; startX = -1f; curX = -1f
            onRectChanged?.invoke(null)
            invalidate()
        }

        private fun imageRect(): RectF {
            val bmp = bitmap ?: return RectF(0f, 0f, width.toFloat(), height.toFloat())
            val scale = minOf(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
            val w = bmp.width * scale; val h = bmp.height * scale
            val left = (width - w) / 2f; val top = (height - h) / 2f
            return RectF(left, top, left + w, top + h)
        }

        fun selectedRect(): FloatArray? {
            if (!hasRect) return null
            val r = imageRect()
            if (r.width() <= 0f || r.height() <= 0f) return null
            val x0 = ((minOf(startX, curX) - r.left) / r.width()).coerceIn(0f, 1f)
            val y0 = ((minOf(startY, curY) - r.top) / r.height()).coerceIn(0f, 1f)
            val x1 = ((maxOf(startX, curX) - r.left) / r.width()).coerceIn(0f, 1f)
            val y1 = ((maxOf(startY, curY) - r.top) / r.height()).coerceIn(0f, 1f)
            if (x1 - x0 < 0.01f || y1 - y0 < 0.01f) return null
            return floatArrayOf(x0, y0, x1, y1)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val r = imageRect()
            val x = event.x.coerceIn(r.left, r.right)
            val y = event.y.coerceIn(r.top, r.bottom)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = x; startY = y; curX = x; curY = y; hasRect = false
                    parent?.requestDisallowInterceptTouchEvent(true)
                    onRectChanged?.invoke(null)
                }
                MotionEvent.ACTION_MOVE -> { curX = x; curY = y }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    curX = x; curY = y
                    hasRect = abs(curX - startX) > dp(18) && abs(curY - startY) > dp(18)
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onRectChanged?.invoke(selectedRect())
                }
            }
            invalidate()
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bmp = bitmap ?: return
            val r = imageRect()
            canvas.drawBitmap(bmp, null, r,
                Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
            if (startX >= 0f && curX >= 0f &&
                (hasRect || abs(curX - startX) > dp(4))) {
                val rect = RectF(minOf(startX, curX), minOf(startY, curY),
                    maxOf(startX, curX), maxOf(startY, curY))
                canvas.drawRect(rect, Paint().apply {
                    color = Color.argb(70, 255, 80, 80); style = Paint.Style.FILL })
                canvas.drawRect(rect, Paint().apply {
                    color = Color.rgb(255, 80, 80); style = Paint.Style.STROKE
                    strokeWidth = dp(2).toFloat(); isAntiAlias = true })
            }
        }
    }

    /**
     * Live document outline: a thin (~2dp) teal-green frame glued to the page
     * edges, no fill/brackets/sweep clutter. The fixed guide frame is drawn
     * ONLY for ID card and passport modes. Displayed corners are interpolated
     * every frame (fast when far, gentle when close) so the outline glides
     * and fades instead of jumping.
     */
    private inner class GuideView(context: android.content.Context) : View(context) {
        private var phase = 0f
        private var shown: FloatArray? = null
        private var shownAlpha = 0f

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            phase = (phase + 0.008f) % 1f
            if (gridOn) drawGrid(canvas)
            val fixedFrame = captureMode == "id" || captureMode == "passport"
            if (fixedFrame) drawFixedFrame(canvas)

            val target = detectedQuad
            if (target != null && captureMode != "qr") {
                val cur = shown
                shown = if (cur == null) target.copyOf() else {
                    val distPx = (0 until 4).maxOf { i ->
                        val a = analysisToView(cur[i * 2], cur[i * 2 + 1], width, height)
                        val b = analysisToView(target[i * 2], target[i * 2 + 1], width, height)
                        kotlin.math.hypot(a[0] - b[0], a[1] - b[1])
                    }
                    val alpha = when {
                        distPx > 140f -> 0.65f
                        distPx > 50f -> 0.50f
                        distPx > 14f -> 0.35f
                        else -> 0.22f
                    }
                    FloatArray(8) { cur[it] + (target[it] - cur[it]) * alpha }
                }
                shownAlpha = minOf(1f, shownAlpha + 0.25f)
            } else {
                shownAlpha = maxOf(0f, shownAlpha - 0.14f)
                if (shownAlpha == 0f) shown = null
            }
            val q = shown
            if (q != null && shownAlpha > 0.02f && captureMode != "qr") {
                val pts = Array(4) { analysisToView(q[it * 2], q[it * 2 + 1], width, height) }
                val path = android.graphics.Path()
                pts.forEachIndexed { i, p ->
                    if (i == 0) path.moveTo(p[0], p[1]) else path.lineTo(p[0], p[1])
                }
                path.close()
                val a = shownAlpha
                // Whisper-light fill so the page reads as "selected".
                canvas.drawPath(path, android.graphics.Paint().apply {
                    color = Color.argb((18 * a).toInt(), 0, 196, 154)
                    style = android.graphics.Paint.Style.FILL; isAntiAlias = true })
                // Soft glow under the thin frame.
                canvas.drawPath(path, android.graphics.Paint().apply {
                    color = Color.argb((70 * a).toInt(), 0, 196, 154)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(5).toFloat(); isAntiAlias = true
                    strokeJoin = android.graphics.Paint.Join.ROUND })
                // The frame itself: thin teal-green, slightly bolder when ready.
                canvas.drawPath(path, android.graphics.Paint().apply {
                    color = Color.argb((255 * a).toInt(), 0, 196, 154)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(2).toFloat() *
                        (if (detectionState == "ready") 1.3f else 1f)
                    isAntiAlias = true
                    strokeJoin = android.graphics.Paint.Join.ROUND })
            }
            if (target != null || shownAlpha > 0f || fixedFrame) {
                postInvalidateDelayed(16)
            }
        }

        private fun drawGrid(canvas: android.graphics.Canvas) {
            val paint = android.graphics.Paint().apply {
                color = Color.argb(70, 255, 255, 255)
                strokeWidth = dp(1).toFloat(); isAntiAlias = true
            }
            for (i in 1..2) {
                canvas.drawLine(width * i / 3f, 0f, width * i / 3f, height.toFloat(), paint)
                canvas.drawLine(0f, height * i / 3f, width.toFloat(), height * i / 3f, paint)
            }
        }

        private fun drawFixedFrame(canvas: android.graphics.Canvas) {
            val left = width * 0.07f; val right = width * 0.93f
            val top = height * 0.20f
            val bottom = if (captureMode == "passport") height * 0.50f else height * 0.46f
            val dim = android.graphics.Path().apply {
                addRect(0f, 0f, width.toFloat(), height.toFloat(), android.graphics.Path.Direction.CW)
                addRoundRect(left, top, right, bottom, dp(20).toFloat(), dp(20).toFloat(),
                    android.graphics.Path.Direction.CCW)
                fillType = android.graphics.Path.FillType.EVEN_ODD
            }
            canvas.drawPath(dim, android.graphics.Paint().apply {
                color = Color.argb(110, 3, 6, 12); style = android.graphics.Paint.Style.FILL })
            canvas.drawRoundRect(left, top, right, bottom, dp(20).toFloat(), dp(20).toFloat(),
                android.graphics.Paint().apply {
                    color = Color.argb(200, 255, 255, 255)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(2).toFloat(); isAntiAlias = true })
            val len = dp(34).toFloat()
            val bp = android.graphics.Paint().apply {
                color = TEAL; style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(4).toFloat(); isAntiAlias = true
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            val corners = arrayOf(
                floatArrayOf(left, top, 1f, 1f), floatArrayOf(right, top, -1f, 1f),
                floatArrayOf(right, bottom, -1f, -1f), floatArrayOf(left, bottom, 1f, -1f))
            for (c in corners) {
                canvas.drawLine(c[0], c[1] + c[3] * len, c[0], c[1], bp)
                canvas.drawLine(c[0], c[1], c[0] + c[2] * len, c[1], bp)
            }
            if (detectedQuad == null) {
                val y = top + (bottom - top) * phase
                canvas.drawLine(left + dp(16), y, right - dp(16), y,
                    android.graphics.Paint().apply {
                        color = Color.argb(160, 0, 196, 154)
                        strokeWidth = dp(2).toFloat(); isAntiAlias = true
                        strokeCap = android.graphics.Paint.Cap.ROUND })
            }
        }
    }

    companion object {
        private val TEAL = Color.rgb(0, 196, 154)
        private val TEAL_DARK = Color.rgb(0, 150, 118)
        private val TEAL_LIGHT = Color.rgb(45, 230, 190)
    }
}
