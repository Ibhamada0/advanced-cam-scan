package com.scanmaster

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.facebook.react.bridge.Promise
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import java.io.File
import java.util.concurrent.Executors

/**
 * In-app CameraX preview.
 *
 * v3.0 black-preview root cause: the view is created with a
 * ThemedReactContext, which is NOT a LifecycleOwner, so the old
 * `(context as? LifecycleOwner) ?: return` silently aborted and the
 * camera was never bound. We now unwrap the context chain to the host
 * Activity (a LifecycleOwner) and surface any failure on screen instead
 * of a silent black preview.
 */
class CameraPreviewView(context: Context) : FrameLayout(context) {
    private val previewView = PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FILL_CENTER
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }
    private val statusText = TextView(context).apply {
        setTextColor(Color.WHITE)
        textSize = 16f
        gravity = Gravity.CENTER
        setPadding(48, 24, 48, 24)
    }
    private val settingsButton = Button(context).apply {
        text = "فتح إعدادات التطبيق"
        setOnClickListener {
            try {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", context.packageName, null))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            } catch (e: Exception) { /* ignore */ }
        }
    }
    private val retryButton = Button(context).apply {
        text = "إعادة المحاولة"
        setOnClickListener { startCamera() }
    }
    private val overlay = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.BLACK)
        visibility = View.GONE
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        addView(statusText)
        addView(settingsButton)
        addView(retryButton)
    }
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var torchOn = false
    private var bound = false
    private val executor = Executors.newSingleThreadExecutor()

    init {
        setBackgroundColor(Color.BLACK)
        addView(previewView)
        addView(overlay)
        activeView = this
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        activeView = this
        post { startCamera() }
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        // React Native does not always re-layout native children; force the
        // preview surface to fill this view so it never stays 0-sized/black.
        previewView.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        previewView.layout(0, 0, width, height)
        overlay.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
        overlay.layout(0, 0, width, height)
    }

    private fun hostActivity(): Activity? {
        var ctx: Context? = context
        while (ctx is ContextWrapper) {
            if (ctx is Activity) return ctx
            ctx = ctx.baseContext
        }
        return ctx as? Activity
    }

    private fun showOverlay(message: String, showSettings: Boolean) {
        post {
            statusText.text = message
            settingsButton.visibility = if (showSettings) View.VISIBLE else View.GONE
            overlay.visibility = View.VISIBLE
        }
    }

    private fun hideOverlay() {
        post { overlay.visibility = View.GONE }
    }

    private fun displayRotation(): Int =
        try { display?.rotation ?: Surface.ROTATION_0 } catch (e: Exception) { Surface.ROTATION_0 }

    private fun startCamera() {
        if (bound) return
        val activity = hostActivity()
        if (activity == null) {
            showOverlay("تعذر الوصول لشاشة الكاميرا، اقفل وافتح تاني", false)
            return
        }
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            showOverlay("إذن الكاميرا مرفوض\nفعّله من إعدادات التطبيق عشان تقدر تمسح", true)
            return
        }
        val owner = activity as? LifecycleOwner
        if (owner == null) {
            showOverlay("تعذر تشغيل الكاميرا على هذا الجهاز", false)
            return
        }
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder()
                    .setTargetRotation(displayRotation()).build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                imageCapture = ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                    .setTargetRotation(displayRotation())
                    .setJpegQuality(97)
                    .build()
                provider.unbindAll()
                camera = provider.bindToLifecycle(
                    owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, imageCapture)
                bound = true
                camera?.cameraControl?.enableTorch(torchOn)
                hideOverlay()
            } catch (e: Exception) {
                bound = false
                showOverlay("تعذر تشغيل الكاميرا: ${e.message ?: "خطأ غير معروف"}", false)
            }
        }, ContextCompat.getMainExecutor(activity))
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        try { camera?.cameraControl?.enableTorch(on) } catch (e: Exception) {}
    }

    fun capture(promise: Promise) {
        val capture = imageCapture
        if (capture == null || !bound) {
            startCamera()
            promise.reject("CAMERA_NOT_READY", "الكاميرا لسه بتجهز، جرّب تاني بعد لحظة")
            return
        }
        capture.targetRotation = displayRotation()
        val dir = File(context.cacheDir, "camera").apply { mkdirs() }
        val file = File(dir, "cap_${System.currentTimeMillis()}.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(options, executor, object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                promise.resolve(file.absolutePath)
            }
            override fun onError(exception: ImageCaptureException) {
                promise.reject("CAPTURE_FAILED", exception.message, exception)
            }
        })
    }

    override fun onDetachedFromWindow() {
        if (activeView === this) activeView = null
        bound = false
        try {
            ProcessCameraProvider.getInstance(context).get().unbindAll()
        } catch (e: Exception) {}
        super.onDetachedFromWindow()
    }

    companion object {
        @Volatile var activeView: CameraPreviewView? = null
    }
}

class CameraPreviewManager : SimpleViewManager<CameraPreviewView>() {
    override fun getName(): String = "ScanCameraView"
    override fun createViewInstance(reactContext: ThemedReactContext): CameraPreviewView =
        CameraPreviewView(reactContext)
}
