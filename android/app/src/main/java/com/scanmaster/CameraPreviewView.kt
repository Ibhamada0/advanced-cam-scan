package com.scanmaster

import android.content.Context
import android.view.Surface
import android.widget.FrameLayout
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
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.uimanager.SimpleViewManager
import com.facebook.react.uimanager.ThemedReactContext
import java.io.File
import java.util.concurrent.Executors

/** In-app CameraX preview. Capture bakes orientation in ScanModule. */
class CameraPreviewView(context: Context) : FrameLayout(context) {
    private val previewView = PreviewView(context).apply {
        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        scaleType = PreviewView.ScaleType.FILL_CENTER
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }
    private var imageCapture: ImageCapture? = null
    private var camera: Camera? = null
    private var torchOn = false
    private val executor = Executors.newSingleThreadExecutor()

    init {
        addView(previewView)
        activeView = this
        post { startCamera() }
    }

    private fun displayRotation(): Int =
        try { display?.rotation ?: Surface.ROTATION_0 } catch (e: Exception) { Surface.ROTATION_0 }

    private fun startCamera() {
        val ctx = context
        val owner = (ctx as? LifecycleOwner) ?: return
        val future = ProcessCameraProvider.getInstance(ctx)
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
                camera?.cameraControl?.enableTorch(torchOn)
            } catch (e: Exception) { /* surfaced on capture */ }
        }, ContextCompat.getMainExecutor(ctx))
    }

    fun setTorch(on: Boolean) {
        torchOn = on
        try { camera?.cameraControl?.enableTorch(on) } catch (e: Exception) {}
    }

    fun capture(promise: Promise) {
        val capture = imageCapture
        if (capture == null) {
            promise.reject("CAMERA_NOT_READY", "الكاميرا لسه بتجهز، جرّب تاني")
            return
        }
        // Rotation at the moment of capture, not at bind time: this is what
        // keeps pages upright whether the phone is portrait or landscape.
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
