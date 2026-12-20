package com.scanmaster

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.AspectRatio
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full native scanner screen.
 *
 * The React Native embedded PreviewView stayed black on the user's
 * S23 Ultra (v3.0/v3.1) even with permission granted, and the torch
 * silently no-opped because the camera never bound. A dedicated
 * Activity owns the CameraX lifecycle directly, which is the
 * documented, reliable hosting model.
 */
class ScannerActivity : AppCompatActivity() {

    private data class Page(var path: String, val originalPath: String, val corners: FloatArray)

    private val modes = listOf(
        "document" to "مستند", "id" to "بطاقة", "passport" to "باسبور",
        "book" to "كتاب", "qr" to "QR")
    private val guides = mapOf(
        "document" to "وجّه الكاميرا على الورقة كلها",
        "id" to "صوّر وجه البطاقة الأول وبعدين ظهرها",
        "passport" to "صفحة البيانات مستوية بدون لمعة",
        "book" to "افتح الكتاب على صفحتين متقابلتين",
        "qr" to "وجّه الكاميرا على الكود")

    private var mode = "document"
    private var batch = false
    private var autoCapture = true
    @Volatile private var detectedQuad: FloatArray? = null
    @Volatile private var detectedConfidence = 0f
    @Volatile private var analysisAspect = 0.75f // rotated analysis w/h
    private var stableCount = 0
    private var lastQuad: FloatArray? = null
    private var lastAutoAt = 0L
    private var needQuadReset = false
    private var lastAnalysisAt = 0L
    private lateinit var guideView: GuideView
    private lateinit var statusPill: TextView
    @Volatile private var detectionState = "search"
    private var lastStatusText = ""
    private lateinit var autoBtn: Button
    private var torchOn = false
    private var busy = false
    private val pages = mutableListOf<Page>()
    private var reviewIndex = -1

    private lateinit var previewView: PreviewView
    private lateinit var titleText: TextView
    private lateinit var guideText: TextView
    private lateinit var flashBtn: Button
    private lateinit var batchBtn: Button
    private lateinit var countText: TextView
    private lateinit var thumbsRow: LinearLayout
    private lateinit var modeButtons: MutableMap<String, Button>
    private lateinit var errorOverlay: LinearLayout
    private lateinit var errorText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var reviewOverlay: FrameLayout
    private lateinit var reviewImage: ImageView
    private lateinit var reviewThumbs: LinearLayout
    private lateinit var reviewTitle: TextView

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val qrBusy = AtomicBoolean(false)
    @Volatile private var qrDone = false
    private var font: Typeface? = null
    private var fontBold: Typeface? = null

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun pill(bg: Int, radius: Int = 999): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg); cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), Color.argb(80, 255, 255, 255))
        }

    private fun gradientPill(c1: Int, c2: Int): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(c1, c2)).apply {
            cornerRadius = dp(999).toFloat()
            setStroke(dp(1), Color.argb(110, 255, 255, 255))
        }

    private fun scrim(top: Boolean): GradientDrawable =
        GradientDrawable(
            if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP,
            intArrayOf(Color.argb(185, 5, 8, 16), Color.argb(0, 5, 8, 16)))

    private fun label(text: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false): TextView =
        TextView(this).apply {
            this.text = text; textSize = size; setTextColor(color)
            typeface = if (bold) fontBold else font
            gravity = Gravity.CENTER
        }

    private fun chip(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text; textSize = 13f; setTextColor(Color.WHITE)
        typeface = fontBold; isAllCaps = false
        background = pill(Color.argb(120, 10, 14, 24))
        elevation = dp(4).toFloat()
        setPadding(dp(12), dp(6), dp(12), dp(6))
        minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra("mode") ?: "document"
        batch = intent.getBooleanExtra("batch", false)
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
            else showError("إذن الكاميرا مرفوض\nفعّله من إعدادات التطبيق عشان تقدر تمسح", true)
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

        // Top bar
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(42), dp(14), dp(22))
            background = scrim(true)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP)
        }
        top.addView(chip("✕") { if (pages.isNotEmpty()) openReview(pages.size - 1) else finish() })
        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(10), 0, dp(10), 0)
        }
        titleText = label("", 19f, Color.WHITE, true).apply { gravity = Gravity.START }
        guideText = label("", 13f, Color.argb(220, 255, 255, 255)).apply { gravity = Gravity.START }
        titleCol.addView(titleText); titleCol.addView(guideText)
        top.addView(titleCol)
        flashBtn = chip("⚡ فلاش") { toggleFlash() }
        top.addView(flashBtn)
        root.addView(top)
        statusPill = label("ابحث عن المستند…", 13f, Color.WHITE, true).apply {
            background = pill(Color.argb(150, 10, 14, 24))
            setPadding(dp(16), dp(7), dp(16), dp(7))
            elevation = dp(6).toFloat()
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(104) }
        }
        root.addView(statusPill)

        // Bottom panel
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.BOTTOM_TOP,
                intArrayOf(Color.argb(225, 5, 8, 16), Color.argb(120, 5, 8, 16))).apply {
                cornerRadii = floatArrayOf(
                    dp(26).toFloat(), dp(26).toFloat(), dp(26).toFloat(), dp(26).toFloat(),
                    0f, 0f, 0f, 0f)
                setStroke(dp(1), Color.argb(60, 255, 255, 255))
            }
            elevation = dp(10).toFloat()
            setPadding(dp(12), dp(14), dp(12), dp(22))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM)
        }
        // Modes row — all visible on the camera page
        val modesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        }
        modeButtons = mutableMapOf()
        for ((key, text) in modes) {
            val b = chip(text) { setMode(key) }.apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(dp(3), 0, dp(3), 0) }
            }
            modeButtons[key] = b
            modesRow.addView(b)
        }
        bottom.addView(modesRow)

        // Thumbnails + count + batch
        val strip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        val countCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnClickListener { if (pages.isNotEmpty()) openReview(pages.size - 1) }
        }
        countText = label("0 صورة", 16f, Color.WHITE, true).apply { gravity = Gravity.START }
        countCol.addView(countText)
        countCol.addView(label("اضغط للمراجعة", 11f, Color.argb(200, 255, 255, 255)).apply { gravity = Gravity.START })
        strip.addView(countCol)
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setPadding(dp(8), 0, dp(8), 0)
        }
        thumbsRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        scroll.addView(thumbsRow)
        strip.addView(scroll)
        batchBtn = chip("") { batch = !batch; refreshUi() }
        strip.addView(batchBtn)
        autoBtn = chip("") { autoCapture = !autoCapture; stableCount = 0; refreshUi() }
        strip.addView(autoBtn)
        bottom.addView(strip)

        // Capture row
        val captureRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(26), dp(8), dp(26), 0)
        }
        captureRow.addView(chip("✓ حفظ") { finishWithPages() }.apply {
            textSize = 16f; setPadding(dp(18), dp(14), dp(18), dp(14))
        })
        captureRow.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        val captureBtn = Button(this).apply {
            text = "📷"; textSize = 30f; isAllCaps = false
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(Color.WHITE, Color.rgb(219, 234, 254))).apply {
                shape = GradientDrawable.OVAL
                setStroke(dp(4), Color.rgb(37, 99, 235))
            }
            elevation = dp(10).toFloat()
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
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
        captureRow.addView(chip("مراجعة") {
            if (pages.isNotEmpty()) openReview(pages.size - 1)
            else toast("لسه ما مسحتش حاجة")
        }.apply { setPadding(dp(18), dp(14), dp(18), dp(14)) })
        bottom.addView(captureRow)
        root.addView(bottom)

        progress = ProgressBar(this).apply {
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER)
        }
        root.addView(progress)

        // Error overlay — real message, never silent black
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
    }

    private fun buildReview(): FrameLayout {
        val overlay = FrameLayout(this).apply {
            setBackgroundColor(Color.rgb(18, 20, 26))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(40), dp(14), dp(20))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(chip("📷 ورقة تانية") { overlay.visibility = View.GONE })
        reviewTitle = label("", 18f, Color.WHITE, true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        head.addView(reviewTitle)
        head.addView(chip("✓ حفظ") { finishWithPages() }.apply {
            background = pill(Color.rgb(37, 99, 235))
        })
        col.addView(head)
        reviewImage = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { setMargins(0, dp(12), 0, dp(12)) }
        }
        col.addView(reviewImage)
        val scroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        reviewThumbs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        scroll.addView(reviewThumbs)
        col.addView(scroll)
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, 0)
        }
        fun action(text: String, fn: () -> Unit) {
            actions.addView(chip(text, fn).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { setMargins(dp(3), 0, dp(3), 0) }
            })
        }
        action("تدوير") { editReview("rotate") }
        action("تحسين") { editReview("magic") }
        action("أبيض وأسود") { editReview("bw") }
        action("الأصل") { editReview("original") }
        action("حذف") {
            if (reviewIndex in pages.indices) {
                pages.removeAt(reviewIndex)
                if (pages.isEmpty()) { overlay.visibility = View.GONE; refreshUi() }
                else openReview(minOf(reviewIndex, pages.size - 1))
                refreshUi()
            }
        }
        col.addView(actions)
        overlay.addView(col)
        return overlay
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    private fun setMode(key: String) {
        mode = key
        detectionState = "search"; stableCount = 0; lastQuad = null; detectedQuad = null
        refreshUi()
        guideView.invalidate()
    }

    /** Detection state pill: searching / move closer / move back / hold / ready. */
    private fun setStatus(state: String, text: String) {
        detectionState = state
        if (text == lastStatusText) return
        lastStatusText = text
        runOnUiThread {
            statusPill.text = text
            statusPill.background = when (state) {
                "ready" -> gradientPill(Color.rgb(22, 163, 74), Color.rgb(16, 185, 129))
                "confident" -> gradientPill(Color.rgb(13, 148, 136), Color.rgb(16, 185, 129))
                "weak", "out", "far" -> gradientPill(Color.rgb(217, 119, 6), Color.rgb(245, 158, 11))
                else -> pill(Color.argb(150, 10, 14, 24))
            }
        }
    }

    private fun refreshUi() {
        titleText.text = when {
            mode == "id" && pages.size == 1 -> "ظهر البطاقة"
            mode == "id" -> "وجه البطاقة"
            else -> modes.firstOrNull { it.first == mode }?.second ?: "مستند"
        }
        guideText.text = guides[mode] ?: ""
        for ((key, btn) in modeButtons) {
            btn.background = if (key == mode) gradientPill(Color.rgb(37, 99, 235), Color.rgb(14, 165, 233)) else pill(Color.argb(110, 255, 255, 255))
        }
        batchBtn.text = if (batch) "Batch شغال" else "Batch مقفول"
        batchBtn.background = if (batch) gradientPill(Color.rgb(37, 99, 235), Color.rgb(14, 165, 233)) else pill(Color.argb(90, 255, 255, 255))
        autoBtn.text = if (autoCapture) "تلقائي شغال" else "تلقائي مقفول"
        autoBtn.background = if (autoCapture) gradientPill(Color.rgb(22, 163, 74), Color.rgb(16, 185, 129)) else pill(Color.argb(90, 255, 255, 255))
        flashBtn.background = if (torchOn) gradientPill(Color.rgb(217, 164, 32), Color.rgb(245, 158, 11)) else pill(Color.argb(120, 10, 14, 24))
        countText.text = "${pages.size} صورة"
        thumbsRow.removeAllViews()
        pages.forEachIndexed { i, page ->
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(52)).apply { setMargins(dp(3), 0, dp(3), 0) }
                setImageBitmap(BitmapFactory.decodeFile(page.path))
                background = pill(Color.argb(160, 255, 255, 255), 10)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                clipToOutline = true
                outlineProvider = object : android.view.ViewOutlineProvider() {
                    override fun getOutline(v: View, o: android.graphics.Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, dp(10).toFloat())
                    }
                }
                setOnClickListener { openReview(i) }
            }
            thumbsRow.addView(iv)
        }
    }

    private fun showError(message: String, settings: Boolean) {
        runOnUiThread {
            errorText.text = message
            errorOverlay.visibility = View.VISIBLE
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
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(displayRotation())
                    .setJpegQuality(97)
                    .setFlashMode(if (torchOn) ImageCapture.FLASH_MODE_ON else ImageCapture.FLASH_MODE_OFF)
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setTargetAspectRatio(AspectRatio.RATIO_16_9)
                    .setTargetRotation(displayRotation())
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(executor) { proxy ->
                    try {
                        if (mode != "qr") analyzeDocument(proxy)
                        if (mode == "qr" && !qrDone && qrBusy.compareAndSet(false, true)) {
                            val media = proxy.image
                            if (media != null) {
                                val input = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
                                val options = BarcodeScannerOptions.Builder()
                                    .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
                                val scanner = BarcodeScanning.getClient(options)
                                val codes = Tasks.await(scanner.process(input), 10, TimeUnit.SECONDS)
                                scanner.close()
                                val value = codes.firstOrNull()?.rawValue
                                if (!value.isNullOrEmpty()) {
                                    qrDone = true
                                    runOnUiThread { finishWithQr(value) }
                                }
                            }
                            qrBusy.set(false)
                        }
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
                showError("تعذر تشغيل الكاميرا:\n${e.message ?: e.javaClass.simpleName}\nجرّب إعادة المحاولة أو اقفل أي تطبيق بيستخدم الكاميرا", false)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun analyzeDocument(proxy: androidx.camera.core.ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastAnalysisAt < 220 || busy || reviewOverlay.visibility == View.VISIBLE) return
        lastAnalysisAt = now
        try {
            // Sample inside cropRect (what the preview actually shows) and
            // convert YUV to RGB: grayscale threw away colour, so the white
            // -paper mask also matched a bright laptop screen.
            val crop = proxy.cropRect
            val w = crop.width(); val h = crop.height()
            val step = maxOf(1, maxOf(w, h) / 420)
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
            val result = ScanProcessing.detectWithConfidence(bmp)
            val rawQuad = result.quad; val detected = result.detected
            detectedConfidence = result.confidence
            if (!detected) {
                detectedQuad = null; stableCount = 0; lastQuad = null; needQuadReset = false
                setStatus("search", "ابحث عن المستند…")
                runOnUiThread {
                    guideText.text = guides[mode] ?: ""
                    guideView.invalidate()
                }
                return
            }
            // Smooth the live outline (EMA) so it glides instead of jumping
            // between frames; a sudden large jump is only trusted after it
            // repeats, which kills one-frame false detections.
            val prev = lastQuad
            val rawMovement = if (prev == null) 1f
                else (0 until 8).maxOf { kotlin.math.abs(rawQuad[it] - prev[it]) }
            val quad = when {
                prev == null -> rawQuad
                rawMovement > 0.16f && stableCount < 2 -> prev
                else -> FloatArray(8) { prev[it] + (rawQuad[it] - prev[it]) * 0.45f }
            }
            detectedQuad = quad
            val movement = if (prev == null) 1f
                else (0 until 8).maxOf { kotlin.math.abs(quad[it] - prev[it]) }
            if (needQuadReset && rawMovement > 0.08f) needQuadReset = false
            stableCount = if (prev != null && rawMovement < 0.025f) stableCount + 1 else 0
            lastQuad = quad
            val insideGuide = quadInsideGuide(quad)
            var area2 = 0f
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                area2 += quad[i * 2] * quad[j * 2 + 1] - quad[j * 2] * quad[i * 2 + 1]
            }
            val quadArea = kotlin.math.abs(area2) / 2f
            when {
                !insideGuide -> setStatus("out", "بعّد الموبايل شوية")
                quadArea < 0.16f -> setStatus("far", "قرّب من المستند")
                detectedConfidence < 0.62f -> setStatus("weak", "ثبّت وحسّن الإضاءة")
                stableCount >= 2 -> setStatus("ready", "جاهز ✓")
                else -> setStatus("confident", "ثبّت لحظة…")
            }
            runOnUiThread {
                guideText.text = guides[mode] ?: ""
                guideView.invalidate()
            }
            if (autoCapture && insideGuide && detectedConfidence >= 0.62f &&
                !needQuadReset && stableCount >= 3 &&
                now - lastAutoAt > 2500) {
                lastAutoAt = now; needQuadReset = true; stableCount = 0
                runOnUiThread { toast("ثبات المستند — التقاط تلقائي"); capture() }
            }
        } catch (e: Exception) { /* keep preview running */ }
    }

    /**
     * Map a normalized analysis-frame point to GuideView pixels.
     * PreviewView FILL_CENTER scales the frame to cover the view and crops
     * the overflow; drawing normalized*width/height (the old code) stretched
     * and shifted the green quad far from the real page.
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
        for (i in 0 until 4) {
            val p = analysisToView(q[i * 2], q[i * 2 + 1], vw, vh)
            val bottomLimit = if (mode == "id" || mode == "passport") 0.56f else 0.78f
            if (p[0] < vw * 0.015f || p[0] > vw * 0.985f ||
                p[1] < vh * 0.06f || p[1] > vh * bottomLimit) return false
        }
        return true
    }

    private fun toggleFlash() {
        torchOn = !torchOn
        val cam = camera
        if (cam == null) {
            toast("الكاميرا لسه بتجهز")
            torchOn = !torchOn
            return
        }
        if (!cam.cameraInfo.hasFlashUnit()) {
            toast("الجهاز ده مفيهوش فلاش")
            torchOn = false
            refreshUi()
            return
        }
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
        capture.takePicture(options, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                try {
                    if (mode == "qr") {
                        val value = decodeQrFile(file.absolutePath)
                        runOnUiThread {
                            busy = false; progress.visibility = View.GONE
                            if (value.isNotEmpty()) finishWithQr(value)
                            else toast("مش شايف كود واضح — قرّب وحاول تاني")
                        }
                        return
                    }
                    val processed = ScanProcessing.process(this@ScannerActivity, file.absolutePath, mode)
                    runOnUiThread {
                        busy = false; progress.visibility = View.GONE
                        pages.add(Page(processed.path, processed.originalPath, processed.corners))
                        refreshUi()
                        when {
                            mode == "id" && pages.size >= 2 -> openReview(pages.size - 1)
                            mode == "id" -> toast("تمام، دلوقتي صوّر ظهر البطاقة")
                            batch -> toast("اتمسحت صفحة ${pages.size} — كمّل اللي بعدها")
                            else -> openReview(pages.size - 1)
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
                    showError("تعذر الالتقاط:\n${exception.message ?: exception.javaClass.simpleName}", false)
                }
            }
        })
    }

    private fun decodeQrFile(path: String): String {
        return try {
            val bmp = ScanProcessing.loadBitmap(path, 1600)
            val options = BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
            val scanner = BarcodeScanning.getClient(options)
            val codes = Tasks.await(
                scanner.process(InputImage.fromBitmap(bmp, 0)), 15, TimeUnit.SECONDS)
            scanner.close(); bmp.recycle()
            codes.firstOrNull()?.rawValue ?: ""
        } catch (e: Exception) { "" }
    }

    private fun openReview(index: Int) {
        if (index !in pages.indices) return
        reviewIndex = index
        reviewTitle.text = "مراجعة المسح (${index + 1} من ${pages.size})"
        reviewImage.setImageBitmap(BitmapFactory.decodeFile(pages[index].path))
        reviewThumbs.removeAllViews()
        pages.forEachIndexed { i, page ->
            val iv = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(68)).apply { setMargins(dp(4), 0, dp(4), 0) }
                setImageBitmap(BitmapFactory.decodeFile(page.path))
                alpha = if (i == index) 1f else 0.55f
                setOnClickListener { openReview(i) }
            }
            reviewThumbs.addView(iv)
        }
        reviewOverlay.visibility = View.VISIBLE
    }

    private fun editReview(action: String) {
        val page = pages.getOrNull(reviewIndex) ?: return
        if (busy) return
        busy = true
        progress.visibility = View.VISIBLE
        executor.execute {
            try {
                page.path = when (action) {
                    "rotate" -> ScanProcessing.rotateFile(this, page.path, 90)
                    "magic" -> ScanProcessing.filterFile(this, page.path, "magic")
                    "bw" -> ScanProcessing.filterFile(this, page.path, "bw")
                    "original" -> page.originalPath
                    else -> page.path
                }
                runOnUiThread {
                    busy = false; progress.visibility = View.GONE
                    openReview(reviewIndex); refreshUi()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    busy = false; progress.visibility = View.GONE
                    toast("تعذر التعديل: ${e.message}")
                }
            }
        }
    }

    private fun finishWithPages() {
        if (pages.isEmpty()) { toast("امسح صفحة الأول"); return }
        val arr = JSONArray()
        for (p in pages) {
            val obj = JSONObject()
            obj.put("path", p.path)
            obj.put("originalPath", p.originalPath)
            val corners = JSONArray()
            p.corners.forEach { corners.put(it.toDouble()) }
            obj.put("corners", corners)
            arr.put(obj)
        }
        setResult(Activity.RESULT_OK, Intent().apply {
            putExtra("pages", arr.toString())
            putExtra("mode", mode)
        })
        finish()
    }

    private fun finishWithQr(value: String) {
        setResult(Activity.RESULT_OK, Intent().apply {
            putExtra("qr", value)
            putExtra("mode", "qr")
        })
        finish()
    }

    override fun onDestroy() {
        try { camera?.cameraControl?.enableTorch(false) } catch (e: Exception) {}
        executor.shutdown()
        super.onDestroy()
    }

    /**
     * Live document outline. The fixed guide frame is drawn ONLY for ID
     * card and passport modes (user request); document/book/QR show just
     * the moving live outline with corner brackets, soft fill and a scan
     * sweep clipped inside the quad. Displayed corners are interpolated
     * every frame so the outline glides and fades instead of jumping.
     */
    private inner class GuideView(context: android.content.Context) : View(context) {
        private var phase = 0f
        private var shown: FloatArray? = null
        private var shownAlpha = 0f

        private fun stateColor(): Int = when (detectionState) {
            "ready", "confident" -> Color.rgb(34, 197, 94)
            "weak", "out", "far" -> Color.rgb(245, 158, 11)
            else -> Color.rgb(56, 189, 248)
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            phase = (phase + 0.006f) % 1f
            val fixedFrame = mode == "id" || mode == "passport"
            if (fixedFrame) drawFixedFrame(canvas)

            val target = detectedQuad
            if (target != null) {
                val cur = shown
                shown = if (cur == null) target.copyOf()
                    else FloatArray(8) { cur[it] + (target[it] - cur[it]) * 0.35f }
                shownAlpha = minOf(1f, shownAlpha + 0.18f)
            } else {
                shownAlpha = maxOf(0f, shownAlpha - 0.12f)
                if (shownAlpha == 0f) shown = null
            }
            val q = shown
            if (q != null && shownAlpha > 0.02f && mode != "qr") {
                val pts = Array(4) { analysisToView(q[it * 2], q[it * 2 + 1], width, height) }
                val path = android.graphics.Path()
                pts.forEachIndexed { i, p -> if (i == 0) path.moveTo(p[0], p[1]) else path.lineTo(p[0], p[1]) }
                path.close()
                val color = stateColor()
                val a = shownAlpha
                // soft fill
                canvas.drawPath(path, android.graphics.Paint().apply {
                    this.color = Color.argb((52 * a).toInt(), Color.red(color), Color.green(color), Color.blue(color))
                    style = android.graphics.Paint.Style.FILL; isAntiAlias = true })
                // scan sweep clipped inside the quad
                canvas.save()
                canvas.clipPath(path)
                val minY = pts.minOf { it[1] }; val maxY = pts.maxOf { it[1] }
                val sweepY = minY + (maxY - minY) * phase
                val sweep = android.graphics.Paint().apply {
                    shader = android.graphics.LinearGradient(
                        0f, sweepY - dp(26), 0f, sweepY + dp(26),
                        intArrayOf(Color.TRANSPARENT,
                            Color.argb((120 * a).toInt(), Color.red(color), Color.green(color), Color.blue(color)),
                            Color.TRANSPARENT),
                        null, android.graphics.Shader.TileMode.CLAMP)
                }
                canvas.drawRect(0f, sweepY - dp(26), width.toFloat(), sweepY + dp(26), sweep)
                canvas.restore()
                // outline
                val pulse = if (detectionState == "ready")
                    1f + 0.25f * kotlin.math.sin(phase * 6.283f * 3f) else 1f
                canvas.drawPath(path, android.graphics.Paint().apply {
                    this.color = Color.argb((235 * a).toInt(), Color.red(color), Color.green(color), Color.blue(color))
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(3).toFloat() * pulse; isAntiAlias = true
                    strokeJoin = android.graphics.Paint.Join.ROUND })
                // corner brackets
                val bracket = android.graphics.Paint().apply {
                    this.color = Color.argb((255 * a).toInt(), 255, 255, 255)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(5).toFloat(); isAntiAlias = true
                    strokeCap = android.graphics.Paint.Cap.ROUND
                }
                for (i in 0 until 4) {
                    val c = pts[i]; val prev = pts[(i + 3) % 4]; val next = pts[(i + 1) % 4]
                    fun toward(t: FloatArray, f: Float) = floatArrayOf(
                        c[0] + (t[0] - c[0]) * f, c[1] + (t[1] - c[1]) * f)
                    val a1 = toward(prev, 0.16f); val a2 = toward(next, 0.16f)
                    canvas.drawLine(a1[0], a1[1], c[0], c[1], bracket)
                    canvas.drawLine(c[0], c[1], a2[0], a2[1], bracket)
                }
            }
            postInvalidateDelayed(33)
        }

        private fun drawFixedFrame(canvas: android.graphics.Canvas) {
            val left = width * 0.07f; val right = width * 0.93f
            val top = height * 0.20f
            val bottom = if (mode == "passport") height * 0.50f else height * 0.46f
            // dim outside the frame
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
                    color = Color.argb(220, 255, 255, 255)
                    style = android.graphics.Paint.Style.STROKE
                    strokeWidth = dp(2).toFloat(); isAntiAlias = true })
            // bold corner brackets on the frame
            val len = dp(34).toFloat()
            val bp = android.graphics.Paint().apply {
                color = Color.rgb(56, 189, 248); style = android.graphics.Paint.Style.STROKE
                strokeWidth = dp(5).toFloat(); isAntiAlias = true
                strokeCap = android.graphics.Paint.Cap.ROUND
            }
            val corners = arrayOf(
                floatArrayOf(left, top, 1f, 1f), floatArrayOf(right, top, -1f, 1f),
                floatArrayOf(right, bottom, -1f, -1f), floatArrayOf(left, bottom, 1f, -1f))
            for (c in corners) {
                canvas.drawLine(c[0], c[1] + c[3] * len, c[0], c[1], bp)
                canvas.drawLine(c[0], c[1], c[0] + c[2] * len, c[1], bp)
            }
            // gentle scan sweep inside frame when nothing detected yet
            if (detectedQuad == null) {
                val y = top + (bottom - top) * phase
                canvas.drawLine(left + dp(16), y, right - dp(16), y,
                    android.graphics.Paint().apply {
                        color = Color.argb(170, 56, 189, 248)
                        strokeWidth = dp(3).toFloat(); isAntiAlias = true
                        strokeCap = android.graphics.Paint.Cap.ROUND })
            }
        }
    }
}
