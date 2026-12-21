package com.scanmaster

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import androidx.core.content.FileProvider
import com.facebook.react.bridge.ActivityEventListener
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.Promise
import com.facebook.react.bridge.ReactApplicationContext
import com.facebook.react.bridge.ReactContextBaseJavaModule
import com.facebook.react.bridge.ReactMethod
import com.facebook.react.modules.core.DeviceEventManagerModule
import com.facebook.react.bridge.ReadableArray
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.pdf.PdfRenderer
import android.media.ExifInterface
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import com.facebook.react.bridge.ReadableMap
import com.facebook.react.bridge.WritableMap
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.json.JSONArray
import com.googlecode.tesseract.android.TessBaseAPI
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions

class ScanModule(private val reactContext: ReactApplicationContext) :
    ReactContextBaseJavaModule(reactContext), ActivityEventListener {

    private var pendingPromise: Promise? = null
    private var pendingKind: String? = null
    @Volatile private var updateCancelled = false
    @Volatile private var updateConnection: HttpURLConnection? = null

    private fun emitUpdateProgress(downloaded: Long, total: Long, speedBps: Double) {
        try {
            val eta = if (speedBps > 0 && total > downloaded) (total - downloaded) / speedBps else -1.0
            val params = Arguments.createMap().apply {
                putDouble("downloaded", downloaded.toDouble())
                putDouble("total", total.toDouble())
                putDouble("percent", if (total > 0) downloaded * 100.0 / total else -1.0)
                putDouble("speedBps", speedBps)
                putDouble("etaSec", eta)
            }
            reactContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                .emit("UpdateProgress", params)
        } catch (e: Exception) { /* JS may not be listening yet */ }
    }

    @ReactMethod
    fun addListener(eventName: String) { /* required for DeviceEventEmitter */ }

    @ReactMethod
    fun removeListeners(count: Double) { /* required for DeviceEventEmitter */ }

    @ReactMethod
    fun setAiMode(mode: String, promise: Promise) {
        try { AiDocumentDetector.setMode(reactApplicationContext, mode) }
        catch (t: Throwable) { /* mode stays whatever it was; never crash */ }
        promise.resolve(AiDocumentDetector.mode)
    }

    @ReactMethod
    fun cancelUpdateDownload(promise: Promise) {
        updateCancelled = true
        try { updateConnection?.disconnect() } catch (e: Exception) {}
        promise.resolve("cancel-requested")
    }

    init { reactContext.addActivityEventListener(this) }

    override fun getName(): String = "ScanNative"

    // ---------- scanning (ML Kit: auto edge detection + perspective crop) ----------
    @ReactMethod
    fun scanDocument(promise: Promise) = startDocumentScan(100, promise)

    @ReactMethod
    fun scanDocumentWithOptions(mode: String, pageLimit: Double, promise: Promise) {
        val limit = when (mode.lowercase(Locale.US)) {
            "id" -> min(2, max(1, pageLimit.toInt()))
            "passport" -> 1
            "book" -> min(100, max(2, pageLimit.toInt()))
            else -> min(100, max(1, pageLimit.toInt()))
        }
        startDocumentScan(limit, promise)
    }

    private fun startDocumentScan(pageLimit: Int, promise: Promise) {
        val activity = currentActivity ?: run { promise.reject("NO_ACTIVITY", "لا توجد شاشة نشطة"); return }
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(pageLimit)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG,
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        val scanner = GmsDocumentScanning.getClient(options)
        scanner.getStartScanIntent(activity)
            .addOnSuccessListener { sender ->
                pendingPromise = promise; pendingKind = "scan"
                try {
                    activity.startIntentSenderForResult(sender, REQ_SCAN, null, 0, 0, 0)
                } catch (e: Exception) {
                    pendingPromise = null; promise.reject("SCAN_START", e.message, e)
                }
            }
            .addOnFailureListener { e -> promise.reject("SCAN_UNAVAILABLE", e.message, e) }
    }

    @ReactMethod
    fun pickImages(promise: Promise) {
        val activity = currentActivity ?: run { promise.reject("NO_ACTIVITY", "لا توجد شاشة نشطة"); return }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "image/*"
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingPromise = promise; pendingKind = "pick"
        activity.startActivityForResult(intent, REQ_PICK)
    }

    @ReactMethod
    fun pickPdf(promise: Promise) {
        val activity = currentActivity ?: run { promise.reject("NO_ACTIVITY", "لا توجد شاشة نشطة"); return }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "application/pdf"
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        pendingPromise = promise; pendingKind = "pdf"
        activity.startActivityForResult(intent, REQ_PICK_PDF)
    }

    @ReactMethod
    fun scanBarcode(promise: Promise) {
        val activity = currentActivity ?: run { promise.reject("NO_ACTIVITY", "لا توجد شاشة نشطة"); return }
        try {
            val options = GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS)
                .enableAutoZoom()
                .allowManualInput()
                .build()
            GmsBarcodeScanning.getClient(activity, options).startScan()
                .addOnSuccessListener { barcode ->
                    val out = Arguments.createMap()
                    out.putString("rawValue", barcode.rawValue ?: "")
                    out.putString("displayValue", barcode.displayValue ?: barcode.rawValue ?: "")
                    out.putInt("format", barcode.format)
                    out.putInt("valueType", barcode.valueType)
                    promise.resolve(out)
                }
                .addOnCanceledListener { promise.resolve(Arguments.createMap()) }
                .addOnFailureListener { e -> promise.reject("BARCODE_FAILED", e.message, e) }
        } catch (e: Exception) {
            promise.reject("BARCODE_UNAVAILABLE", e.message, e)
        }
    }


    override fun onActivityResult(activity: Activity, requestCode: Int, resultCode: Int, data: Intent?) {
        val promise = pendingPromise ?: return
        if (requestCode != REQ_SCAN && requestCode != REQ_PICK && requestCode != REQ_PICK_PDF && requestCode != REQ_SCANNER && requestCode != REQ_FOLDER) return
        pendingPromise = null
        val kind = pendingKind; pendingKind = null
        if (kind == "folder") {
            val out = Arguments.createMap()
            val uri = data?.data
            if (resultCode == Activity.RESULT_OK && uri != null) {
                try {
                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    reactContext.contentResolver.takePersistableUriPermission(uri, flags)
                    val docId = android.provider.DocumentsContract.getTreeDocumentId(uri)
                    val name = docId.substringAfterLast(':').substringAfterLast('/')
                        .ifBlank { "مجلد الحفظ" }
                    SyncScan.saveFolder(reactContext, uri, name)
                    out.putString("uri", uri.toString())
                    out.putString("name", name)
                } catch (t: Throwable) {
                    promise.reject("FOLDER_FAILED", t.message, t as? Exception)
                    return
                }
            } else {
                out.putString("uri", ""); out.putString("name", "")
            }
            promise.resolve(out)
            return
        }
        if (kind == "scanner") {
            val out = Arguments.createMap()
            if (resultCode == Activity.RESULT_OK && data != null) {
                out.putString("mode", data.getStringExtra("mode") ?: "document")
                out.putString("action", data.getStringExtra("action") ?: "pages")
                out.putString("captureMode", data.getStringExtra("captureMode") ?: "")
                out.putBoolean("batch", data.getBooleanExtra("batch", false))
                out.putBoolean("enhance", data.getBooleanExtra("enhance", false))
                out.putBoolean("hd", data.getBooleanExtra("hd", true))
                out.putString("qr", data.getStringExtra("qr") ?: "")
                val pagesArr = Arguments.createArray()
                try {
                    val json = org.json.JSONArray(data.getStringExtra("pages") ?: "[]")
                    for (i in 0 until json.length()) {
                        val o = json.getJSONObject(i)
                        val page = Arguments.createMap()
                        page.putString("path", o.optString("path"))
                        page.putString("originalPath", o.optString("originalPath"))
                        page.putString("basePath", o.optString("basePath", o.optString("path")))
                        page.putString("filter", o.optString("filter", "original"))
                        val corners = Arguments.createArray()
                        val cj = o.optJSONArray("corners")
                        if (cj != null) for (j in 0 until cj.length()) corners.pushDouble(cj.optDouble(j))
                        page.putArray("corners", corners)
                        pagesArr.pushMap(page)
                    }
                } catch (e: Exception) { /* empty pages */ }
                out.putArray("pages", pagesArr)
            } else {
                out.putString("mode", "document"); out.putString("qr", ""); out.putString("action", "pages")
                out.putArray("pages", Arguments.createArray())
            }
            promise.resolve(out)
            return
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            promise.resolve(Arguments.createArray()); return
        }
        Thread {
            try {
                val uris = mutableListOf<Uri>()
                if (kind == "scan") {
                    val result = GmsDocumentScanningResult.fromActivityResultIntent(data)
                    result?.pages?.forEach { uris.add(it.imageUri) }
                } else {
                    val clip: ClipData? = data.clipData
                    if (clip != null) {
                        for (i in 0 until clip.itemCount) uris.add(clip.getItemAt(i).uri)
                    } else data.data?.let { uris.add(it) }
                }
                val out = Arguments.createArray()
                val dir = File(reactContext.cacheDir, "imports").apply { mkdirs() }
                if (kind == "pdf") {
                    val uri = data.data ?: throw IllegalArgumentException("لم يتم اختيار PDF")
                    val pfd = reactContext.contentResolver.openFileDescriptor(uri, "r")
                        ?: throw IllegalStateException("تعذر فتح PDF")
                    pfd.use { descriptor ->
                        PdfRenderer(descriptor).use { renderer ->
                            val count = min(renderer.pageCount, 100)
                            for (i in 0 until count) {
                                renderer.openPage(i).use { page ->
                                    val scale = 3000f / max(page.width, page.height)
                                    val bmp = Bitmap.createBitmap(
                                        max(1, (page.width * scale).toInt()),
                                        max(1, (page.height * scale).toInt()),
                                        Bitmap.Config.ARGB_8888)
                                    bmp.eraseColor(Color.WHITE)
                                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                    val f = File(dir, "pdf_${System.currentTimeMillis()}_$i.jpg")
                                    FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
                                    bmp.recycle()
                                    autoOrientFile(f)
                                    out.pushString(f.absolutePath)
                                }
                            }
                        }
                    }
                    promise.resolve(out)
                    return@Thread
                }
                uris.forEachIndexed { i, uri ->
                    val f = File(dir, "img_${System.currentTimeMillis()}_$i.jpg")
                    // Preserve the scanner/original JPEG bytes untouched whenever possible:
                    // decoding + recompressing here was silently degrading every scan.
                    val orientation = try {
                        reactContext.contentResolver.openInputStream(uri)?.use { input ->
                            ExifInterface(input).getAttributeInt(
                                ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                        } ?: ExifInterface.ORIENTATION_NORMAL
                    } catch (e: Exception) { ExifInterface.ORIENTATION_NORMAL }
                    if (orientation == ExifInterface.ORIENTATION_NORMAL ||
                        orientation == ExifInterface.ORIENTATION_UNDEFINED) {
                        reactContext.contentResolver.openInputStream(uri)?.use { input ->
                            FileOutputStream(f).use { input.copyTo(it) }
                        }
                    } else {
                        val bmp = decodeUriNormalized(uri)
                        if (bmp != null) {
                            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
                            bmp.recycle()
                        }
                    }
                    if (f.exists() && f.length() > 0) {
                        // EXIF alone is not enough: scanner/gallery files often carry
                        // sideways or upside-down pixels with normal EXIF, so verify
                        // the actual text direction and straighten the page.
                        autoOrientFile(f)
                        out.pushString(f.absolutePath)
                    }
                }
                promise.resolve(out)
            } catch (e: Exception) {
                promise.reject("IMPORT_FAILED", e.message, e)
            }
        }.start()
    }


    // ---------- in-app camera: full native ScannerActivity ----------
    // The RN-embedded PreviewView stayed black on the user's S23 Ultra
    // (v3.0/v3.1) and the torch silently no-opped; the scanner now runs
    // as its own Activity owning the CameraX lifecycle directly.
    @ReactMethod
    fun openScanner(mode: String, batch: Boolean, promise: Promise) {
        val activity = currentActivity ?: run { promise.reject("NO_ACTIVITY", "لا توجد شاشة نشطة"); return }
        pendingPromise = promise; pendingKind = "scanner"
        val intent = Intent(activity, ScannerActivity::class.java).apply {
            putExtra("mode", mode)
            putExtra("batch", batch)
        }
        activity.startActivityForResult(intent, REQ_SCANNER)
        // No slide/split transition between home and camera (v4.5 flicker fix).
        @Suppress("DEPRECATION")
        activity.overridePendingTransition(0, 0)
    }

    /**
     * Rotation needed to make text upright, from ML Kit line angles.
     * Median line direction snapped to 0/90/180/270. 0 when unsure.
     */
    private fun mlKitTextRotation(sample: Bitmap): Int {
        return try {
            val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val result = Tasks.await(recognizer.process(InputImage.fromBitmap(sample, 0)), 20, TimeUnit.SECONDS)
            val angles = mutableListOf<Double>()
            for (block in result.textBlocks) for (line in block.lines) {
                val pts = line.cornerPoints ?: continue
                if (pts.size < 2) continue
                val dx = (pts[1].x - pts[0].x).toDouble()
                val dy = (pts[1].y - pts[0].y).toDouble()
                if (kotlin.math.hypot(dx, dy) < 24) continue
                var deg = Math.toDegrees(kotlin.math.atan2(dy, dx))
                if (deg < 0) deg += 360
                angles.add(deg)
            }
            recognizer.close()
            if (angles.size < 2) return 0
            angles.sort()
            val median = angles[angles.size / 2]
            // Line direction ~0 = upright, ~90 = text runs downward (rotate -90),
            // ~180 = upside down, ~270 = text runs upward (rotate +90).
            when {
                median < 45 || median >= 315 -> 0
                median < 135 -> 270
                median < 225 -> 180
                else -> 90
            }
        } catch (e: Exception) { 0 }
    }

    /** Bake EXIF into pixels, then straighten by text direction. Returns upright file. */
    private fun bakeOrientation(file: File, forcePortrait: Boolean): File {
        try {
            val orientation = FileInputStream(file).use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }
            var bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return file
            var changed = false
            if (orientation != ExifInterface.ORIENTATION_NORMAL &&
                orientation != ExifInterface.ORIENTATION_UNDEFINED) {
                bmp = applyExifOrientation(bmp, orientation); changed = true
            }
            // Text-direction check on a sample (ML Kit angles, Tesseract fallback).
            val scale = 1100f / max(bmp.width, bmp.height)
            val sample = if (scale < 1f) Bitmap.createScaledBitmap(
                bmp, max(1, (bmp.width * scale).toInt()), max(1, (bmp.height * scale).toInt()), true) else bmp
            var rotation = mlKitTextRotation(sample)
            if (rotation == 0) rotation = detectTextRotation(sample)
            // A portrait document is upright or upside down — never let
            // weak Latin-OCR evidence on an Arabic page rotate it sideways.
            if (forcePortrait && bmp.height >= bmp.width &&
                (rotation == 90 || rotation == 270)) rotation = 0
            if (sample !== bmp) sample.recycle()
            // Portrait modes: a landscape page is sideways by definition;
            // if text check was unsure, rotate so the long side is vertical.
            if (rotation == 0 && forcePortrait && bmp.width > bmp.height) rotation = 90
            if (rotation != 0) { bmp = rotateBitmap(bmp, rotation); changed = true }
            if (changed) {
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
            }
            bmp.recycle()
        } catch (e: Exception) { /* keep original */ }
        return file
    }

    private fun perspectiveCropInternal(path: String, flat: FloatArray): String {
        val src = loadBitmap(path, 4200)
        val w = src.width.toFloat(); val h = src.height.toFloat()
        val srcPts = FloatArray(8)
        for (i in 0 until 4) {
            srcPts[i * 2] = flat[i * 2].coerceIn(0f, 1f) * w
            srcPts[i * 2 + 1] = flat[i * 2 + 1].coerceIn(0f, 1f) * h
        }
        fun dist(a: Int, b: Int): Float {
            val dx = srcPts[a * 2] - srcPts[b * 2]; val dy = srcPts[a * 2 + 1] - srcPts[b * 2 + 1]
            return kotlin.math.sqrt(dx * dx + dy * dy)
        }
        val outW = max(200, ((dist(0, 1) + dist(3, 2)) / 2f).toInt())
        val outH = max(200, ((dist(0, 3) + dist(1, 2)) / 2f).toInt())
        val dstPts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
        val matrix = Matrix()
        if (!matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) return path
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out); canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(src, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        src.recycle()
        return saveBitmap(out, "crop")
    }

    /**
     * Full capture pipeline: bake orientation upright, auto edge crop,
     * mode finishing (passport aspect / book split handled in JS).
     * Resolves {path, corners:[8 normalized], detected}.
     */
    @ReactMethod
    fun processCaptured(path: String, mode: String, promise: Promise) {
        Thread {
            try {
                val processed = ScanProcessing.process(reactContext, path, mode)
                val corners = Arguments.createArray()
                processed.corners.forEach { corners.pushDouble(it.toDouble()) }
                val out = Arguments.createMap()
                out.putString("path", processed.path)
                out.putString("originalPath", processed.originalPath)
                out.putArray("corners", corners)
                out.putBoolean("detected", processed.detected)
                promise.resolve(out)
            } catch (e: Exception) { promise.reject("PROCESS_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun decodeBarcodeImage(path: String, promise: Promise) {
        Thread {
            try {
                val bmp = loadBitmap(path, 1600)
                val options = BarcodeScannerOptions.Builder()
                    .setBarcodeFormats(Barcode.FORMAT_ALL_FORMATS).build()
                val scanner = BarcodeScanning.getClient(options)
                val codes = Tasks.await(
                    scanner.process(InputImage.fromBitmap(bmp, 0)), 20, TimeUnit.SECONDS)
                scanner.close(); bmp.recycle()
                val out = Arguments.createMap()
                var first = codes.firstOrNull()
                if (first == null) {
                    // ZXing (Apache-2.0) fallback: pure-Java, works without Play services.
                    try {
                        val bmp2 = loadBitmap(path, 1600)
                        val pixels = IntArray(bmp2.width * bmp2.height)
                        bmp2.getPixels(pixels, 0, bmp2.width, 0, 0, bmp2.width, bmp2.height)
                        val source = com.google.zxing.RGBLuminanceSource(bmp2.width, bmp2.height, pixels)
                        val bitmap = com.google.zxing.BinaryBitmap(
                            com.google.zxing.common.HybridBinarizer(source))
                        val hints = mapOf(
                            com.google.zxing.DecodeHintType.TRY_HARDER to true,
                            com.google.zxing.DecodeHintType.POSSIBLE_FORMATS to
                                com.google.zxing.BarcodeFormat.values().toList())
                        val zxingResult = com.google.zxing.MultiFormatReader().decode(bitmap, hints)
                        bmp2.recycle()
                        out.putString("rawValue", zxingResult.text ?: "")
                        out.putString("displayValue", zxingResult.text ?: "")
                        promise.resolve(out)
                        return@Thread
                    } catch (e: Exception) { /* fall through to empty result */ }
                }
                out.putString("rawValue", first?.rawValue ?: "")
                out.putString("displayValue", first?.displayValue ?: first?.rawValue ?: "")
                promise.resolve(out)
            } catch (e: Exception) { promise.reject("BARCODE_FAILED", e.message, e) }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {}

    // ---------- storage ----------
    private fun docsRoot(): File = File(reactContext.filesDir, "documents").apply { mkdirs() }

    @ReactMethod
    fun storePages(docId: String, paths: ReadableArray, promise: Promise) {
        Thread {
            try {
                val dir = File(docsRoot(), docId).apply { mkdirs() }
                val out = Arguments.createArray()
                for (i in 0 until paths.size()) {
                    val src = File(paths.getString(i) ?: continue)
                    if (!src.exists()) continue
                    val dst = File(dir, "page_${System.currentTimeMillis()}_${System.nanoTime()}_$i.jpg")
                    src.copyTo(dst, overwrite = true)
                    out.pushString(dst.absolutePath)
                }
                promise.resolve(out)
            } catch (e: Exception) { promise.reject("STORE_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun deleteDoc(docId: String, promise: Promise) {
        Thread {
            try { File(docsRoot(), docId).deleteRecursively(); promise.resolve(true) }
            catch (e: Exception) { promise.reject("DELETE_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun deleteFile(path: String, promise: Promise) {
        Thread { try { promise.resolve(File(path).delete()) } catch (e: Exception) { promise.reject("DELETE_FAILED", e.message, e) } }.start()
    }

    // ---------- image processing ----------

    private fun applyExifOrientation(bmp: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { matrix.postRotate(90f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> { matrix.postRotate(270f); matrix.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return bmp
        }
        val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
        if (out !== bmp) bmp.recycle()
        return out
    }

    private fun decodeUriNormalized(uri: Uri): Bitmap? {
        val bmp = reactContext.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
            ?: return null
        if (Build.VERSION.SDK_INT < 24) return bmp
        return try {
            val orientation = reactContext.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
            applyExifOrientation(bmp, orientation)
        } catch (e: Exception) { bmp }
    }

    // Exact-cap decode shared with ScanProcessing (v4.10): the old
    // power-of-two-only version decoded up to ~2x the requested cap.
    private fun loadBitmap(path: String, maxDim: Int = 4200, maxPixels: Long = 0L): Bitmap =
        ScanProcessing.loadBitmap(path, maxDim, maxPixels)

    private fun saveBitmap(bmp: Bitmap, prefix: String): String {
        val dir = File(reactContext.cacheDir, "processed").apply { mkdirs() }
        val f = File(dir, "${prefix}_${System.currentTimeMillis()}.jpg")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
        return f.absolutePath
    }

    private fun rotateBitmap(src: Bitmap, degrees: Int): Bitmap {
        if (degrees % 360 == 0) return src
        val m = Matrix().apply { postRotate(degrees.toFloat()) }
        return Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
    }

    /**
     * Detect the rotation (0/90/180/270) that makes the page text upright by
     * OCR-scoring each direction with Tesseract (Arabic + English). Returns 0
     * when the page already reads upright or no clear text is found, so
     * photos and landscape documents are never flipped on a guess.
     */
    private fun detectTextRotation(sample: Bitmap): Int {
        val tess = TessBaseAPI()
        try {
            if (!tess.init(ensureTessData(), "ara+eng")) return 0
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            fun score(rotation: Int): Triple<Double, Int, Int> {
                val img = rotateBitmap(sample, rotation)
                tess.setImage(img)
                val text = tess.utF8Text ?: ""
                val letters = text.count { it.isLetter() }
                val conf = try { tess.meanConfidence() } catch (e: Exception) { 0 }
                if (img !== sample) img.recycle()
                val value = conf * (1.0 + kotlin.math.ln(1.0 + letters)) + letters * 0.5
                return Triple(value, letters, conf)
            }
            val upright = score(0)
            // Fast path: page already reads well upright — do not touch it.
            if (upright.second >= 15 && upright.third >= 50) return 0
            var bestRotation = 0
            var best = upright
            for (rotation in intArrayOf(90, 180, 270)) {
                val candidate = score(rotation)
                if (candidate.first > best.first) { best = candidate; bestRotation = rotation }
            }
            return if (bestRotation != 0 && best.second >= 8 &&
                best.first > upright.first * 1.18) bestRotation else 0
        } catch (e: Exception) {
            return 0
        } finally {
            try { tess.recycle() } catch (e: Exception) { /* ignore */ }
        }
    }

    /** Straighten a scanned/imported page in place when its text is sideways or upside down. */
    private fun autoOrientFile(file: File) {
        try {
            if (!file.exists() || file.length() == 0L) return
            bakeOrientation(file, false)
        } catch (e: Exception) { /* keep the original page untouched on any failure */ }
    }

    private fun matrixFilter(src: Bitmap, cm: ColorMatrix): Bitmap {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
        canvas.drawBitmap(src, 0f, 0f, paint)
        return out
    }

    private fun contrastMatrix(contrast: Float, brightness: Float, saturation: Float): ColorMatrix {
        val cm = ColorMatrix()
        val t = (1f - contrast) * 127.5f + brightness
        cm.set(floatArrayOf(
            contrast, 0f, 0f, 0f, t,
            0f, contrast, 0f, 0f, t,
            0f, 0f, contrast, 0f, t,
            0f, 0f, 0f, 1f, 0f))
        val sat = ColorMatrix(); sat.setSaturation(saturation)
        cm.postConcat(sat)
        return cm
    }

    private fun adaptiveThreshold(src: Bitmap): Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val gray = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            gray[i] = (0.299f * Color.red(c) + 0.587f * Color.green(c) + 0.114f * Color.blue(c)).toInt()
        }
        // integral image
        val integral = LongArray((w + 1) * (h + 1))
        for (y in 0 until h) {
            var rowSum = 0L
            for (x in 0 until w) {
                rowSum += gray[y * w + x]
                integral[(y + 1) * (w + 1) + x + 1] = integral[y * (w + 1) + x + 1] + rowSum
            }
        }
        val radius = max(12, min(w, h) / 40)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val y1 = max(0, y - radius); val y2 = min(h - 1, y + radius)
            for (x in 0 until w) {
                val x1 = max(0, x - radius); val x2 = min(w - 1, x + radius)
                val count = (x2 - x1 + 1) * (y2 - y1 + 1)
                val sum = integral[(y2 + 1) * (w + 1) + x2 + 1] - integral[y1 * (w + 1) + x2 + 1] -
                    integral[(y2 + 1) * (w + 1) + x1] + integral[y1 * (w + 1) + x1]
                val mean = sum / count
                out[y * w + x] = if (gray[y * w + x] < mean - 14) Color.BLACK else Color.WHITE
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    /** Shadow removal: divide by an estimated background (downscaled + smoothed). */
    private fun magicColor(srcIn: Bitmap): Bitmap {
        // Keep full scanner resolution; downscaling here destroyed text detail.
        val src = srcIn
        val w = src.width; val h = src.height
        val small = Bitmap.createScaledBitmap(src, max(8, w / 24), max(8, h / 24), true)
        val bg = Bitmap.createScaledBitmap(small, w, h, true)
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val bgPx = IntArray(w * h); bg.getPixels(bgPx, 0, w, 0, 0, w, h)
        val out = IntArray(w * h)
        for (i in px.indices) {
            fun norm(v: Int, b: Int): Int {
                val r = (v * 255f / max(b, 70)).toInt()
                return min(255, max(0, ((r - 128) * 1.04f + 133).toInt()))
            }
            out[i] = Color.rgb(
                norm(Color.red(px[i]), Color.red(bgPx[i])),
                norm(Color.green(px[i]), Color.green(bgPx[i])),
                norm(Color.blue(px[i]), Color.blue(bgPx[i])))
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    @ReactMethod
    fun applyFilter(path: String, filter: String, promise: Promise) {
        Thread {
            var src: Bitmap? = null
            var result: Bitmap? = null
            try {
                // Filter layer cap (v4.10): exact 3600px / 10MP max so
                // a huge base page cannot OOM the filter chain.
                val loaded = loadBitmap(path, 3600, 10_000_000L)
                src = loaded
                val out = when (filter) {
                    "enhance" -> matrixFilter(loaded, contrastMatrix(1.12f, 6f, 0.97f))
                    "gray" -> matrixFilter(loaded, contrastMatrix(1.08f, 4f, 0f))
                    "bw" -> enhanceModeBitmap(loaded, "bw", 0.9f)
                    "magic" -> enhanceModeBitmap(loaded, "natural", 0.8f)
                    "noshadow" -> enhanceModeBitmap(loaded, "shadow", 0.95f)
                    "deblur" -> enhanceModeBitmap(loaded, "deblur", 0.9f)
                    "document" -> enhanceModeBitmap(loaded, "document", 0.85f)
                    "photo" -> sharpenBitmap(matrixFilter(loaded, contrastMatrix(1.06f, 3f, 1.1f)), 0.25f)
                    "vivid" -> sharpenBitmap(matrixFilter(loaded, contrastMatrix(1.12f, 2f, 1.32f)), 0.3f)
                    "warm" -> temperatureFilter(loaded, 18f)
                    "cool" -> temperatureFilter(loaded, -18f)
                    "sepia" -> sepiaFilter(loaded)
                    "invert" -> invertFilter(loaded)
                    else -> loaded
                }
                result = out
                promise.resolve(saveBitmap(out, "page"))
            } catch (t: Throwable) {
                promise.reject("FILTER_FAILED", "تعذر تطبيق الفلتر: ${t.message}", t)
            } finally {
                try { if (result !== src) result?.recycle() } catch (t: Throwable) {}
                try { src?.recycle() } catch (t: Throwable) {}
            }
        }.start()
    }

    @ReactMethod
    fun rotate(path: String, degrees: Double, promise: Promise) {
        Thread {
            try {
                val src = loadBitmap(path, 4000)
                val m = Matrix().apply { postRotate(degrees.toFloat()) }
                val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
                promise.resolve(saveBitmap(out, "rot"))
            } catch (e: Exception) { promise.reject("ROTATE_FAILED", e.message, e) }
        }.start()
    }

    // ---------- PDF / share / gallery ----------
    @ReactMethod
    fun makePdf(paths: ReadableArray, name: String, promise: Promise) {
        Thread {
            try {
                val doc = PdfDocument()
                val pageW = 595; val pageH = 842; val margin = 24f
                for (i in 0 until paths.size()) {
                    val bmp = loadBitmap(paths.getString(i) ?: continue, 3200)
                    val info = PdfDocument.PageInfo.Builder(pageW, pageH, i + 1).create()
                    val page = doc.startPage(info)
                    page.canvas.drawColor(Color.WHITE)
                    val scale = min((pageW - 2 * margin) / bmp.width, (pageH - 2 * margin) / bmp.height)
                    val dw = bmp.width * scale; val dh = bmp.height * scale
                    val left = (pageW - dw) / 2; val top = (pageH - dh) / 2
                    page.canvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh),
                        Paint().apply { isFilterBitmap = true })
                    doc.finishPage(page)
                    bmp.recycle()
                }
                val dir = File(reactContext.filesDir, "pdfs").apply { mkdirs() }
                val safe = name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").ifBlank { "document" }
                val out = File(dir, "$safe.pdf")
                FileOutputStream(out).use { doc.writeTo(it) }
                doc.close()
                promise.resolve(out.absolutePath)
            } catch (e: Exception) { promise.reject("PDF_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun shareFile(path: String, mime: String, promise: Promise) {
        try {
            val file = File(path)
            val uri = FileProvider.getUriForFile(reactContext, "com.scanmaster.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            val chooser = Intent.createChooser(intent, "مشاركة").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(chooser)
            promise.resolve(true)
        } catch (e: Exception) { promise.reject("SHARE_FAILED", e.message, e) }
    }

    @ReactMethod
    fun saveToGallery(path: String, promise: Promise) {
        Thread {
            try {
                val bmp = loadBitmap(path, 4000)
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, "AdvancedCamScan_${System.currentTimeMillis()}.jpg")
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= 29) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AdvancedCamScan")
                    }
                }
                val uri = reactContext.contentResolver.insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("تعذر الحفظ في المعرض")
                reactContext.contentResolver.openOutputStream(uri)?.use {
                    bmp.compress(Bitmap.CompressFormat.JPEG, 97, it)
                }
                promise.resolve(true)
            } catch (e: Exception) { promise.reject("GALLERY_FAILED", e.message, e) }
        }.start()
    }

    // ---------- OCR (PP-OCRv5 offline AI primary; Tesseract/ML Kit fallback) ----------
    private fun ensureTessData(): String {
        val base = File(reactContext.filesDir, "tesseract")
        val tessDir = File(base, "tessdata").apply { mkdirs() }
        for (lang in listOf("ara", "eng")) {
            val out = File(tessDir, "$lang.traineddata")
            val assetSize = try {
                reactContext.assets.openFd("tessdata/$lang.traineddata").use { it.length }
            } catch (e: Exception) { -1L }
            if (!out.exists() || (assetSize > 0 && out.length() != assetSize)) {
                reactContext.assets.open("tessdata/$lang.traineddata").use { input ->
                    FileOutputStream(out).use { input.copyTo(it) }
                }
            }
        }
        return base.absolutePath
    }

    /** Grayscale + contrast + upscale small pages: noticeably better Arabic OCR. */
    private fun preprocessForOcr(path: String): Bitmap {
        var bmp = loadBitmap(path, 3200)
        if (bmp.width < 1600) {
            val scale = 1600f / bmp.width
            bmp = Bitmap.createScaledBitmap(
                bmp, 1600, max(1, (bmp.height * scale).toInt()), true)
        }
        val gray = matrixFilter(bmp, contrastMatrix(1.35f, 8f, 0f))
        return sharpenBitmap(gray, 0.35f)
    }

    private fun tesseractOcr(path: String, lang: String): String {
        val tess = TessBaseAPI()
        try {
            val dataPath = ensureTessData()
            if (!tess.init(dataPath, lang)) {
                throw IllegalStateException("تعذر تهيئة محرك OCR العربي")
            }
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(preprocessForOcr(path))
            return (tess.utF8Text ?: "").trim()
        } finally {
            try { tess.recycle() } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun mlKitOcr(path: String): String {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val latch = CountDownLatch(1)
            var resultText = ""
            var failure: Exception? = null
            val image = InputImage.fromFilePath(reactContext, Uri.fromFile(File(path)))
            recognizer.process(image)
                .addOnSuccessListener { resultText = it.text; latch.countDown() }
                .addOnFailureListener { e -> failure = e; latch.countDown() }
            latch.await(60, TimeUnit.SECONDS)
            if (failure != null) throw failure!!
            return resultText
        } finally {
            try { recognizer.close() } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun runOcr(path: String, lang: String): String {
        // PP-OCRv5 offline AI engine first (Arabic + English); any
        // failure or empty result falls back to Tesseract / ML Kit.
        try {
            PpOcrEngine.init(reactContext)
            val bmp = loadBitmap(path, 2600)
            val text = PpOcrEngine.ocr(bmp, lang)
            if (!text.isNullOrBlank()) return text
        } catch (t: Throwable) {
            // fall through to the legacy engines
        }
        return when (lang) {
            "ara" -> tesseractOcr(path, "ara")
            "ara+eng" -> tesseractOcr(path, "ara+eng")
            else -> mlKitOcr(path)
        }
    }

    @ReactMethod
    fun ocr(path: String, lang: String, promise: Promise) {
        Thread {
            try { promise.resolve(runOcr(path, lang)) }
            catch (e: Exception) { promise.reject("OCR_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun setClipboard(text: String, promise: Promise) {
        try {
            val cm = reactContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("Advanced Cam Scan", text))
            promise.resolve(true)
        } catch (e: Exception) { promise.reject("CLIP_FAILED", e.message, e) }
    }

    // ---------- advanced image tools ----------
    private fun sharpenBitmap(src: Bitmap, amount: Float): Bitmap {
        if (amount <= 0f) return src
        val w = src.width; val h = src.height
        if (w < 3 || h < 3) return src
        val px = IntArray(w * h); src.getPixels(px, 0, w, 0, 0, w, h)
        val out = px.copyOf()
        val center = 1f + 4f * amount
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                fun channel(shift: Int): Int {
                    val c = (px[i] shr shift) and 0xff
                    val neighbors = ((px[i - 1] shr shift) and 0xff) + ((px[i + 1] shr shift) and 0xff) +
                        ((px[i - w] shr shift) and 0xff) + ((px[i + w] shr shift) and 0xff)
                    return min(255, max(0, (c * center - neighbors * amount).toInt()))
                }
                out[i] = Color.rgb(channel(16), channel(8), channel(0))
            }
        }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun temperatureFilter(src: Bitmap, amount: Float): Bitmap {
        val cm = ColorMatrix(floatArrayOf(
            1f, 0f, 0f, 0f, amount,
            0f, 1f, 0f, 0f, amount * 0.25f,
            0f, 0f, 1f, 0f, -amount,
            0f, 0f, 0f, 1f, 0f))
        return matrixFilter(src, cm)
    }

    private fun sepiaFilter(src: Bitmap): Bitmap {
        val cm = ColorMatrix(floatArrayOf(
            0.393f, 0.769f, 0.189f, 0f, 0f,
            0.349f, 0.686f, 0.168f, 0f, 0f,
            0.272f, 0.534f, 0.131f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f))
        return matrixFilter(src, cm)
    }

    private fun invertFilter(src: Bitmap): Bitmap {
        val cm = ColorMatrix(floatArrayOf(
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f))
        return matrixFilter(src, cm)
    }

    /** Blend enhanced over original so colors/text are never destroyed. */
    private fun blendBitmap(base: Bitmap, over: Bitmap, alpha: Float): Bitmap {
        if (base.width != over.width || base.height != over.height) return over
        val out = base.copy(Bitmap.Config.ARGB_8888, true)
        val canvas = Canvas(out)
        val paint = Paint().apply { this.alpha = (alpha.coerceIn(0f, 1f) * 255).toInt() }
        canvas.drawBitmap(over, 0f, 0f, paint)
        return out
    }

    private fun autoEnhanceBitmap(src: Bitmap, strength: Float): Bitmap {
        // Gentle, safe enhancement: partial shadow removal blended with the
        // original, mild contrast, light sharpening. The previous full-strength
        // pipeline washed out text, colors, stamps and signatures.
        val s = min(1f, max(0f, strength))
        var out = blendBitmap(src, magicColor(src), 0.45f * s)
        out = matrixFilter(out, contrastMatrix(1f + 0.08f * s, 4f * s, 1f - 0.04f * s))
        out = sharpenBitmap(out, 0.25f * s)
        return out
    }

    @ReactMethod
    fun autoEnhance(path: String, strength: Double, promise: Promise) {
        Thread {
            try {
                val src = loadBitmap(path, 4200)
                promise.resolve(saveBitmap(autoEnhanceBitmap(src, strength.toFloat()), "smart"))
            } catch (e: Exception) { promise.reject("ENHANCE_FAILED", e.message, e) }
        }.start()
    }


    // ---------- premium crop + enhancement (v2.4) ----------

    /** Gentle denoise: blend a slightly smoothed copy, keeps text edges. */
    private fun denoiseLight(src: Bitmap, alpha: Float): Bitmap {
        if (alpha <= 0f) return src
        val small = Bitmap.createScaledBitmap(src, max(8, src.width / 2), max(8, src.height / 2), true)
        val smooth = Bitmap.createScaledBitmap(small, src.width, src.height, true)
        return blendBitmap(src, smooth, alpha.coerceIn(0f, 0.35f))
    }

    private fun enhanceModeBitmap(src: Bitmap, mode: String, strength: Float): Bitmap {
        val s = strength.coerceIn(0f, 1f)
        if (s <= 0.01f || mode == "original") return src
        return when (mode) {
            // طبيعي: إزالة ظل جزئية ممزوجة، ألوان وأختام محفوظة
            "natural", "magic", "enhance" -> {
                var out = denoiseLight(src, 0.12f * s)
                out = blendBitmap(out, magicColor(out), 0.42f * s)
                out = matrixFilter(out, contrastMatrix(1f + 0.07f * s, 3f * s, 1f - 0.02f * s))
                sharpenBitmap(out, 0.22f * s)
            }
            // مستند: تبييض خلفية أقوى لكن ممزوج حتى لا يحترق النص
            "document" -> {
                var out = blendBitmap(src, magicColor(src), 0.68f * s)
                out = matrixFilter(out, contrastMatrix(1f + 0.11f * s, 6f * s, 1f - 0.35f * s))
                sharpenBitmap(out, 0.3f * s)
            }
            // أبيض وأسود ناعم: عتبة متكيفة ممزوجة مع رمادي حتى لا تضيع التفاصيل
            "bw" -> {
                val gray = matrixFilter(src, contrastMatrix(1.06f, 3f, 0f))
                blendBitmap(gray, adaptiveThreshold(src), 0.55f + 0.45f * s)
            }
            // بدون ظل قوي: تقسيم على خلفية إضاءة مقدّرة بمقياس واسع،
            // ممزوج بقوة عالية مع حماية النص الداكن من الاحتراق
            "shadow" -> {
                var out = blendBitmap(src, magicColor(src), 0.88f * s)
                out = matrixFilter(out, contrastMatrix(1f + 0.09f * s, 5f * s, 1f - 0.12f * s))
                sharpenBitmap(out, 0.28f * s)
            }
            // إزالة ضبابية: تنعيم خفيف للضوضاء ثم حدة أقوى على الحواف
            "deblur" -> {
                var out = denoiseLight(src, 0.16f * s)
                out = matrixFilter(out, contrastMatrix(1f + 0.08f * s, 3f * s, 1f))
                sharpenBitmap(out, 0.55f * s)
            }
            "gray" -> matrixFilter(src, contrastMatrix(1f + 0.06f * s, 3f * s, 0f))
            // صورة: ألوان طبيعية وحدة خفيفة
            "photo", "vivid" -> {
                var out = denoiseLight(src, 0.1f * s)
                out = matrixFilter(out, contrastMatrix(1f + 0.05f * s, 2f * s, 1f + 0.12f * s))
                sharpenBitmap(out, 0.25f * s)
            }
            else -> autoEnhanceBitmap(src, s)
        }
    }

    /**
     * Offline AI dewarp (AADD + UVDoc fallback): flatten a curved
     * book/document page. Work is capped exactly at 2600px/6MP.
     * Rejects with a stage code (DEWARP_LOAD/GRID/INFERENCE/REMAP/…)
     * and an Arabic reason so JS keeps the original and can say why.
     */
    @ReactMethod
    fun dewarpPage(path: String, promise: Promise) {
        Thread {
            var src: Bitmap? = null
            var out: Bitmap? = null
            try {
                src = loadBitmap(path, AiDewarp.MAX_WORK_DIM, AiDewarp.MAX_WORK_PIXELS)
                out = AiDewarp.dewarp(reactContext, src)
                promise.resolve(saveBitmap(out, "dewarp"))
            } catch (e: AiDewarp.DewarpException) {
                android.util.Log.w("AiDewarp", "dewarpPage stage=${e.stage}: ${e.message}")
                promise.reject("DEWARP_${e.stage}", e.message, e)
            } catch (t: Throwable) {
                android.util.Log.w("AiDewarp", "dewarpPage failed: ${t.message}", t)
                promise.reject("DEWARP_FAILED", "تعذر فك الانحناء: ${t.message}", t)
            } finally {
                try { out?.recycle() } catch (t: Throwable) {}
                try { src?.recycle() } catch (t: Throwable) {}
            }
        }.start()
    }

    // ---------- optional visual-understanding pack (LFM2.5-VL) ----------

    @ReactMethod
    fun visionStatus(promise: Promise) {
        try { promise.resolve(VisionPack.statusMap(reactContext)) }
        catch (t: Throwable) { promise.reject("VISION_STATUS_FAILED", t.message, t) }
    }

    @ReactMethod
    fun visionDownload(promise: Promise) {
        Thread {
            try {
                VisionPack.download(reactContext) { downloaded, total, fileKey ->
                    try {
                        val params = Arguments.createMap().apply {
                            putDouble("downloaded", downloaded.toDouble())
                            putDouble("total", total.toDouble())
                            putDouble("percent", if (total > 0) downloaded * 100.0 / total else -1.0)
                            putString("file", fileKey)
                        }
                        reactContext.getJSModule(DeviceEventManagerModule.RCTDeviceEventEmitter::class.java)
                            .emit("VisionDownloadProgress", params)
                    } catch (e: Exception) { /* JS may not be listening */ }
                }
                promise.resolve(VisionPack.statusMap(reactContext))
            } catch (t: Throwable) {
                promise.reject("VISION_DOWNLOAD_FAILED", t.message, t)
            }
        }.start()
    }

    @ReactMethod
    fun visionCancelDownload(promise: Promise) {
        VisionPack.cancelDownload()
        promise.resolve("cancel-requested")
    }

    @ReactMethod
    fun visionDelete(promise: Promise) {
        Thread {
            try {
                VisionPack.deletePack(reactContext)
                promise.resolve(VisionPack.statusMap(reactContext))
            } catch (t: Throwable) { promise.reject("VISION_DELETE_FAILED", t.message, t) }
        }.start()
    }

    @ReactMethod
    fun visionSetEnabled(enabled: Boolean, promise: Promise) {
        try {
            VisionPack.setEnabled(reactContext, enabled)
            promise.resolve(VisionPack.statusMap(reactContext))
        } catch (t: Throwable) { promise.reject("VISION_ENABLE_FAILED", t.message, t) }
    }

    /** Downscaled JPEG copy of a page for the vision model. */
    @ReactMethod
    fun visionPrepareImage(path: String, promise: Promise) {
        Thread {
            try { promise.resolve(VisionPack.prepareImage(reactContext, path)) }
            catch (t: Throwable) { promise.reject("VISION_PREPARE_FAILED", t.message, t) }
        }.start()
    }

    @ReactMethod
    fun enhancePreview(path: String, mode: String, strength: Double, promise: Promise) {
        Thread {
            try {
                val src = loadBitmap(path, 4200)
                promise.resolve(saveBitmap(enhanceModeBitmap(src, mode, strength.toFloat()), "preview"))
            } catch (e: Exception) { promise.reject("ENHANCE_FAILED", e.message, e) }
        }.start()
    }

    /**
     * Smart corner detection for gallery imports (DocumentDetector).
     * Returns normalized [x1,y1,x2,y2,x3,y3,x4,y4] (TL,TR,BR,BL).
     */
    @ReactMethod
    fun detectCorners(path: String, promise: Promise) {
        Thread {
            try {
                // Same smart engine as live preview and capture processing:
                // multi-strategy candidates scored by edge support, contrast
                // and geometry; low confidence returns the full frame.
                val (flat, detected) = ScanProcessing.detectCorners(path)
                val out = Arguments.createArray()
                flat.forEach { out.pushDouble(it.toDouble()) }
                val result = Arguments.createMap()
                result.putArray("corners", out)
                result.putBoolean("detected", detected)
                promise.resolve(result)
            } catch (e: Exception) { promise.reject("DETECT_FAILED", e.message, e) }
        }.start()
    }

    /** High-quality perspective crop from normalized corners (TL,TR,BR,BL). */
    @ReactMethod
    fun perspectiveCrop(path: String, corners: ReadableArray, promise: Promise) {
        Thread {
            try {
                val src = loadBitmap(path, 4200)
                val w = src.width.toFloat(); val h = src.height.toFloat()
                val srcPts = FloatArray(8)
                for (i in 0 until 4) {
                    srcPts[i * 2] = (corners.getDouble(i * 2).toFloat().coerceIn(0f, 1f)) * w
                    srcPts[i * 2 + 1] = (corners.getDouble(i * 2 + 1).toFloat().coerceIn(0f, 1f)) * h
                }
                fun dist(a: Int, b: Int): Float {
                    val dx = srcPts[a * 2] - srcPts[b * 2]; val dy = srcPts[a * 2 + 1] - srcPts[b * 2 + 1]
                    return kotlin.math.sqrt(dx * dx + dy * dy)
                }
                val outW = max(200, ((dist(0, 1) + dist(3, 2)) / 2f).toInt())
                val outH = max(200, ((dist(0, 3) + dist(1, 2)) / 2f).toInt())
                val dstPts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())
                val matrix = Matrix()
                if (!matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)) {
                    promise.reject("CROP_FAILED", "زوايا غير صالحة"); return@Thread
                }
                val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(src, matrix, paint)
                promise.resolve(saveBitmap(out, "crop"))
            } catch (e: Exception) { promise.reject("CROP_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun adjustImage(
        path: String, brightness: Double, contrast: Double, saturation: Double,
        sharpness: Double, temperature: Double, promise: Promise
    ) {
        Thread {
            try {
                val src = loadBitmap(path, 4200)
                val c = 1f + (contrast.toFloat().coerceIn(-100f, 100f) / 100f)
                val sat = 1f + (saturation.toFloat().coerceIn(-100f, 100f) / 100f)
                var out = matrixFilter(src, contrastMatrix(c, brightness.toFloat() * 1.2f, max(0f, sat)))
                if (temperature != 0.0) out = temperatureFilter(out, temperature.toFloat() * 0.45f)
                out = sharpenBitmap(out, (sharpness.toFloat().coerceIn(0f, 100f) / 100f) * 1.1f)
                promise.resolve(saveBitmap(out, "adjusted"))
            } catch (e: Exception) { promise.reject("ADJUST_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun transformImage(
        path: String, rotation: Double, flipHorizontal: Boolean, flipVertical: Boolean,
        cropLeft: Double, cropTop: Double, cropRight: Double, cropBottom: Double,
        promise: Promise
    ) {
        Thread {
            try {
                var bmp = loadBitmap(path, 4000)
                val left = (bmp.width * cropLeft.coerceIn(0.0, 0.9)).toInt()
                val top = (bmp.height * cropTop.coerceIn(0.0, 0.9)).toInt()
                val right = (bmp.width * (1.0 - cropRight.coerceIn(0.0, 0.9))).toInt()
                val bottom = (bmp.height * (1.0 - cropBottom.coerceIn(0.0, 0.9))).toInt()
                if (right > left + 20 && bottom > top + 20 &&
                    (left > 0 || top > 0 || right < bmp.width || bottom < bmp.height)) {
                    bmp = Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
                }
                val matrix = Matrix()
                if (flipHorizontal) matrix.postScale(-1f, 1f)
                if (flipVertical) matrix.postScale(1f, -1f)
                if (rotation != 0.0) matrix.postRotate(rotation.toFloat())
                val out = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
                promise.resolve(saveBitmap(out, "transformed"))
            } catch (e: Exception) { promise.reject("TRANSFORM_FAILED", e.message, e) }
        }.start()
    }

    private fun drawStrokes(canvas: Canvas, json: String, rect: RectF, color: Int, strokeWidth: Float) {
        if (json.isBlank()) return
        val strokes = JSONArray(json)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = Paint.Style.STROKE
            this.strokeWidth = strokeWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        for (i in 0 until strokes.length()) {
            val points = strokes.optJSONArray(i) ?: continue
            if (points.length() == 0) continue
            val path = Path()
            for (j in 0 until points.length()) {
                val point = points.optJSONArray(j) ?: continue
                val x = rect.left + (point.optDouble(0, 0.0).toFloat().coerceIn(0f, 1f) * rect.width())
                val y = rect.top + (point.optDouble(1, 0.0).toFloat().coerceIn(0f, 1f) * rect.height())
                if (j == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, paint)
        }
    }

    @ReactMethod
    fun annotateImage(
        path: String, watermark: String, signatureJson: String,
        drawingJson: String, note: String, promise: Promise
    ) {
        Thread {
            try {
                val src = loadBitmap(path, 3200)
                val out = src.copy(Bitmap.Config.ARGB_8888, true)
                val canvas = Canvas(out)
                if (watermark.isNotBlank()) {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.argb(72, 20, 90, 78)
                        textSize = max(28f, out.width / 18f)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        textAlign = Paint.Align.CENTER
                    }
                    canvas.save()
                    canvas.rotate(-28f, out.width / 2f, out.height / 2f)
                    var y = -out.height / 3f
                    while (y < out.height * 1.35f) {
                        var x = -out.width / 3f
                        while (x < out.width * 1.35f) {
                            canvas.drawText(watermark, x, y, paint)
                            x += paint.measureText(watermark) + out.width / 5f
                        }
                        y += paint.textSize * 3.2f
                    }
                    canvas.restore()
                }
                drawStrokes(
                    canvas, drawingJson,
                    RectF(0f, 0f, out.width.toFloat(), out.height.toFloat()),
                    Color.rgb(220, 38, 38), max(4f, out.width / 260f))
                if (signatureJson.isNotBlank()) {
                    val boxW = out.width * 0.42f
                    val boxH = out.height * 0.18f
                    val rect = RectF(out.width - boxW - out.width * 0.05f,
                        out.height - boxH - out.height * 0.05f,
                        out.width - out.width * 0.05f, out.height - out.height * 0.05f)
                    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(205, 255, 255, 255) }
                    canvas.drawRoundRect(rect, 18f, 18f, bg)
                    drawStrokes(canvas, signatureJson, rect, Color.rgb(15, 45, 90), max(4f, out.width / 300f))
                }
                if (note.isNotBlank()) {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        textSize = max(26f, out.width / 30f)
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                    }
                    val pad = out.width * 0.035f
                    val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 10, 61, 52) }
                    canvas.drawRoundRect(
                        RectF(pad, pad, min(out.width - pad, pad + paint.measureText(note) + pad * 2),
                            pad + paint.textSize * 1.8f), 16f, 16f, bg)
                    canvas.drawText(note, pad * 2, pad + paint.textSize * 1.25f, paint)
                }
                promise.resolve(saveBitmap(out, "annotated"))
            } catch (e: Exception) { promise.reject("ANNOTATE_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun combineImages(paths: ReadableArray, layout: String, promise: Promise) {
        Thread {
            try {
                val bitmaps = mutableListOf<Bitmap>()
                for (i in 0 until paths.size()) {
                    paths.getString(i)?.let { bitmaps.add(loadBitmap(it, 3200)) }
                }
                if (bitmaps.isEmpty()) throw IllegalArgumentException("لا توجد صور")
                if (layout == "idcard") {
                    // صفحة A4 أنيقة: وجه البطاقة أعلى والظهر أسفل مع هوامش وظل خفيف
                    val pageW = 1654; val pageH = 2339
                    val out = Bitmap.createBitmap(pageW, pageH, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    canvas.drawColor(Color.WHITE)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
                    val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(38, 0, 0, 0) }
                    val margin = 150f
                    val slotH = (pageH - margin * 2) / bitmaps.size
                    bitmaps.forEachIndexed { i, bmp ->
                        val maxW = pageW - margin * 2
                        val scale = min(maxW / bmp.width, (slotH - 90f) / bmp.height)
                        val w = bmp.width * scale; val h = bmp.height * scale
                        val left = (pageW - w) / 2f
                        val top = margin + i * slotH + (slotH - h) / 2f
                        canvas.drawRoundRect(RectF(left + 6f, top + 10f, left + w + 6f, top + h + 10f), 36f, 36f, shadow)
                        canvas.drawBitmap(bmp, null, RectF(left, top, left + w, top + h), paint)
                    }
                    promise.resolve(saveBitmap(out, "idcard"))
                    return@Thread
                }
                val horizontal = layout == "horizontal"
                val targetW = if (horizontal) bitmaps.sumOf { it.width } else bitmaps.maxOf { it.width }
                val targetH = if (horizontal) bitmaps.maxOf { it.height } else bitmaps.sumOf { it.height }
                val scale = min(1f, 3600f / max(targetW, targetH))
                val out = Bitmap.createBitmap(
                    max(1, (targetW * scale).toInt()), max(1, (targetH * scale).toInt()),
                    Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(Color.WHITE)
                var offset = 0f
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
                bitmaps.forEach { bmp ->
                    if (horizontal) {
                        val h = out.height.toFloat()
                        val w = bmp.width * (h / bmp.height)
                        canvas.drawBitmap(bmp, null, RectF(offset, 0f, offset + w, h), paint)
                        offset += w
                    } else {
                        val w = out.width.toFloat()
                        val h = bmp.height * (w / bmp.width)
                        canvas.drawBitmap(bmp, null, RectF(0f, offset, w, offset + h), paint)
                        offset += h
                    }
                }
                promise.resolve(saveBitmap(out, "combined"))
            } catch (e: Exception) { promise.reject("COMBINE_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun padToAspect(path: String, aspect: Double, promise: Promise) {
        Thread {
            try {
                val src = loadBitmap(path, 3600)
                val targetAspect = aspect.toFloat().coerceIn(0.3f, 3.5f)
                val srcAspect = src.width.toFloat() / src.height
                val outW: Int; val outH: Int
                if (srcAspect > targetAspect) { outW = src.width; outH = (src.width / targetAspect).toInt() }
                else { outH = src.height; outW = (src.height * targetAspect).toInt() }
                val out = Bitmap.createBitmap(max(1, outW), max(1, outH), Bitmap.Config.ARGB_8888)
                val canvas = Canvas(out)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
                canvas.drawBitmap(src, ((outW - src.width) / 2).toFloat(), ((outH - src.height) / 2).toFloat(), paint)
                promise.resolve(saveBitmap(out, "passport"))
            } catch (e: Exception) { promise.reject("PAD_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun splitImage(path: String, mode: String, promise: Promise) {
        Thread {
            try {
                val src = loadBitmap(path, 3600)
                val out = Arguments.createArray()
                if (mode == "horizontal") {
                    val half = src.height / 2
                    out.pushString(saveBitmap(Bitmap.createBitmap(src, 0, 0, src.width, half), "split"))
                    out.pushString(saveBitmap(Bitmap.createBitmap(src, 0, half, src.width, src.height - half), "split"))
                } else {
                    val half = src.width / 2
                    // Book spreads: right page first for Arabic books is handled in JS if desired.
                    out.pushString(saveBitmap(Bitmap.createBitmap(src, 0, 0, half, src.height), "split"))
                    out.pushString(saveBitmap(Bitmap.createBitmap(src, half, 0, src.width - half, src.height), "split"))
                }
                promise.resolve(out)
            } catch (e: Exception) { promise.reject("SPLIT_FAILED", e.message, e) }
        }.start()
    }

    // ---------- export ----------
    private fun safeName(name: String): String =
        name.replace(Regex("[^\\p{L}\\p{N} _-]"), "").trim().ifBlank { "AdvancedCamScan" }

    private fun exportDir(): File = File(reactContext.cacheDir, "exports").apply { mkdirs() }

    private fun compressFormat(format: String): Bitmap.CompressFormat = when (format.lowercase(Locale.US)) {
        "png" -> Bitmap.CompressFormat.PNG
        "webp" -> if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        else -> Bitmap.CompressFormat.JPEG
    }

    private fun extensionFor(format: String): String = when (format.lowercase(Locale.US)) {
        "png" -> "png"; "webp" -> "webp"; else -> "jpg"
    }

    @ReactMethod
    fun exportImage(path: String, format: String, quality: Double, name: String, promise: Promise) {
        Thread {
            try {
                val bmp = loadBitmap(path, 4000)
                val ext = extensionFor(format)
                val out = File(exportDir(), "${safeName(name)}.$ext")
                FileOutputStream(out).use {
                    bmp.compress(compressFormat(format), quality.toInt().coerceIn(35, 100), it)
                }
                promise.resolve(out.absolutePath)
            } catch (e: Exception) { promise.reject("EXPORT_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun exportImages(paths: ReadableArray, format: String, quality: Double, name: String, promise: Promise) {
        Thread {
            try {
                val out = Arguments.createArray()
                val ext = extensionFor(format)
                for (i in 0 until paths.size()) {
                    val srcPath = paths.getString(i) ?: continue
                    val bmp = loadBitmap(srcPath, 4000)
                    val file = File(exportDir(), "${safeName(name)}_${i + 1}.$ext")
                    FileOutputStream(file).use {
                        bmp.compress(compressFormat(format), quality.toInt().coerceIn(35, 100), it)
                    }
                    out.pushString(file.absolutePath)
                }
                promise.resolve(out)
            } catch (e: Exception) { promise.reject("EXPORT_FAILED", e.message, e) }
        }.start()
    }

    private fun pageDimensions(pageSize: String, landscape: Boolean): Pair<Int, Int> {
        val base = when (pageSize.uppercase(Locale.US)) {
            "LETTER" -> 612 to 792
            "LEGAL" -> 612 to 1008
            "A5" -> 420 to 595
            "A3" -> 842 to 1191
            else -> 595 to 842
        }
        return if (landscape) base.second to base.first else base
    }

    @ReactMethod
    fun makePdfOptions(
        paths: ReadableArray, name: String, pageSize: String, quality: String,
        orientation: String, marginMm: Double, watermark: String, promise: Promise
    ) {
        Thread {
            try {
                val doc = PdfDocument()
                val maxDim = when (quality.lowercase(Locale.US)) {
                    "small" -> 1050; "medium" -> 1550; else -> 2300
                }
                for (i in 0 until paths.size()) {
                    val path = paths.getString(i) ?: continue
                    var bmp = loadBitmap(path, maxDim)
                    if (watermark.isNotBlank()) {
                        val annotated = bmp.copy(Bitmap.Config.ARGB_8888, true)
                        val c = Canvas(annotated)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.argb(58, 20, 90, 78)
                            textSize = max(34f, annotated.width / 16f)
                            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                            textAlign = Paint.Align.CENTER
                        }
                        c.save(); c.rotate(-28f, annotated.width / 2f, annotated.height / 2f)
                        c.drawText(watermark, annotated.width / 2f, annotated.height / 2f, paint)
                        c.restore(); bmp = annotated
                    }
                    val landscape = orientation == "landscape" ||
                        (orientation == "auto" && bmp.width > bmp.height)
                    val (pageW, pageH) = pageDimensions(pageSize, landscape)
                    val margin = (marginMm.coerceIn(0.0, 30.0) * 72.0 / 25.4).toFloat()
                    val info = PdfDocument.PageInfo.Builder(pageW, pageH, i + 1).create()
                    val page = doc.startPage(info)
                    page.canvas.drawColor(Color.WHITE)
                    val scale = min((pageW - 2 * margin) / bmp.width, (pageH - 2 * margin) / bmp.height)
                    val dw = bmp.width * scale; val dh = bmp.height * scale
                    val left = (pageW - dw) / 2; val top = (pageH - dh) / 2
                    page.canvas.drawBitmap(bmp, null, RectF(left, top, left + dw, top + dh),
                        Paint().apply { isFilterBitmap = true })
                    doc.finishPage(page)
                    bmp.recycle()
                }
                val dir = File(reactContext.filesDir, "pdfs").apply { mkdirs() }
                val out = File(dir, "${safeName(name)}.pdf")
                FileOutputStream(out).use { doc.writeTo(it) }
                doc.close()
                promise.resolve(out.absolutePath)
            } catch (e: Exception) { promise.reject("PDF_FAILED", e.message, e) }
        }.start()
    }

    private fun escapeXml(text: String): String = text
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        .replace("\"", "&quot;").replace("'", "&apos;")

    private fun docxParagraph(text: String, style: String? = null, align: String? = null): String {
        val isArabic = text.any { it.code in 0x0600..0x06FF || it.code in 0x0750..0x077F }
        val styleXml = if (style != null) "<w:pStyle w:val=\"$style\"/>" else ""
        val effectiveAlign = align ?: if (isArabic) "right" else null
        val alignXml = if (effectiveAlign != null) "<w:jc w:val=\"$effectiveAlign\"/>" else ""
        val bidiXml = if (isArabic) "<w:bidi/>" else ""
        val runPr = if (isArabic)
            "<w:rPr><w:rFonts w:cs=\"Calibri\"/><w:rtl/><w:szCs w:val=\"24\"/></w:rPr>" else ""
        val runs = text.split("\n").joinToString("") { line ->
            "<w:r>$runPr<w:t xml:space=\"preserve\">${escapeXml(line)}</w:t></w:r><w:r><w:br/></w:r>"
        }
        return "<w:p><w:pPr>$styleXml$bidiXml$alignXml<w:spacing w:after=\"140\" w:line=\"320\" w:lineRule=\"auto\"/></w:pPr>$runs</w:p>"
    }

    private fun writeDocx(outFile: File, title: String, body: String, imagePaths: List<String>) {
        val media = mutableListOf<Triple<String, File, Pair<Int, Int>>>()
        imagePaths.forEachIndexed { index, path ->
            val file = File(path)
            if (file.exists()) {
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(path, opts)
                val ext = file.extension.lowercase(Locale.US).let {
                    if (it == "png") "png" else "jpg"
                }
                media.add(Triple("word/media/image${index + 1}.$ext", file,
                    max(1, opts.outWidth) to max(1, opts.outHeight)))
            }
        }
        val contentTypes = StringBuilder()
        contentTypes.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        contentTypes.append("<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">")
        contentTypes.append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>")
        contentTypes.append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>")
        contentTypes.append("<Default Extension=\"jpg\" ContentType=\"image/jpeg\"/>")
        contentTypes.append("<Default Extension=\"jpeg\" ContentType=\"image/jpeg\"/>")
        contentTypes.append("<Default Extension=\"png\" ContentType=\"image/png\"/>")
        contentTypes.append("<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>")
        contentTypes.append("<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>")
        contentTypes.append("<Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>")
        contentTypes.append("</Types>")

        val rootRels = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/>
              <Relationship Id="rId2" Type="http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties" Target="docProps/core.xml"/>
            </Relationships>""".trimIndent()

        val docRels = StringBuilder()
        docRels.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        docRels.append("<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">")
        docRels.append("<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>")
        media.forEachIndexed { index, item ->
            docRels.append("<Relationship Id=\"rId${index + 10}\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"${item.first.removePrefix("word/")}\"/>")
        }
        docRels.append("</Relationships>")

        val styles = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:style w:type="paragraph" w:default="1" w:styleId="Normal">
                <w:name w:val="Normal"/>
                <w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/><w:sz w:val="24"/><w:szCs w:val="24"/></w:rPr>
              </w:style>
              <w:style w:type="paragraph" w:styleId="Title">
                <w:name w:val="Title"/><w:basedOn w:val="Normal"/>
                <w:pPr><w:jc w:val="center"/><w:spacing w:after="300"/></w:pPr>
                <w:rPr><w:b/><w:color w:val="0A3D34"/><w:sz w:val="42"/><w:szCs w:val="42"/></w:rPr>
              </w:style>
              <w:style w:type="paragraph" w:styleId="Heading1">
                <w:name w:val="heading 1"/><w:basedOn w:val="Normal"/>
                <w:pPr><w:spacing w:before="300" w:after="160"/></w:pPr>
                <w:rPr><w:b/><w:color w:val="0B7A63"/><w:sz w:val="30"/><w:szCs w:val="30"/></w:rPr>
              </w:style>
            </w:styles>""".trimIndent()

        val document = StringBuilder()
        document.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>")
        document.append("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" ")
        document.append("xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" ")
        document.append("xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" ")
        document.append("xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" ")
        document.append("xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">")
        document.append("<w:body>")
        document.append(docxParagraph(title.ifBlank { "Advanced Cam Scan" }, "Title", "center"))
        document.append(docxParagraph("تم الإنشاء بواسطة Advanced Cam Scan — IBHAMADA", null, "center"))
        val sections = body.split(Regex("\\n\\s*---\\s*\\n"))
        sections.forEachIndexed { index, section ->
            if (sections.size > 1) document.append(docxParagraph("الصفحة ${index + 1}", "Heading1"))
            section.split(Regex("\\n\\s*\\n")).forEach { paragraph ->
                if (paragraph.isNotBlank()) document.append(docxParagraph(paragraph.trim()))
            }
        }
        if (media.isNotEmpty()) {
            document.append(docxParagraph("صور الصفحات", "Heading1"))
            media.forEachIndexed { index, item ->
                val (imgW, imgH) = item.third
                val maxCx = 5486400L
                val maxCy = 7772400L
                var cx = maxCx
                var cy = (maxCx * imgH / max(1, imgW)).coerceAtMost(maxCy)
                if (cy == maxCy) cx = (maxCy * imgW / max(1, imgH)).coerceAtMost(maxCx)
                document.append("<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr><w:r><w:drawing>")
                document.append("<wp:inline distT=\"0\" distB=\"0\" distL=\"0\" distR=\"0\">")
                document.append("<wp:extent cx=\"$cx\" cy=\"$cy\"/>")
                document.append("<wp:docPr id=\"${index + 1}\" name=\"Page ${index + 1}\"/>")
                document.append("<a:graphic><a:graphicData uri=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">")
                document.append("<pic:pic><pic:nvPicPr><pic:cNvPr id=\"${index + 1}\" name=\"image${index + 1}\"/><pic:cNvPicPr/></pic:nvPicPr>")
                document.append("<pic:blipFill><a:blip r:embed=\"rId${index + 10}\"/><a:stretch><a:fillRect/></a:stretch></pic:blipFill>")
                document.append("<pic:spPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"$cx\" cy=\"$cy\"/></a:xfrm>")
                document.append("<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></pic:spPr></pic:pic>")
                document.append("</a:graphicData></a:graphic></wp:inline></w:drawing></w:r></w:p>")
                if (index < media.size - 1) {
                    document.append("<w:p><w:r><w:br w:type=\"page\"/></w:r></w:p>")
                }
            }
        }
        document.append("<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/>")
        document.append("<w:pgMar w:top=\"1134\" w:right=\"1134\" w:bottom=\"1134\" w:left=\"1134\" ")
        document.append("w:header=\"708\" w:footer=\"708\" w:gutter=\"0\"/></w:sectPr>")
        document.append("</w:body></w:document>")

        val core = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>
            <cp:coreProperties xmlns:cp="http://schemas.openxmlformats.org/package/2006/metadata/core-properties"
              xmlns:dc="http://purl.org/dc/elements/1.1/">
              <dc:title>${escapeXml(title)}</dc:title>
              <dc:creator>IBHAMADA</dc:creator>
              <cp:lastModifiedBy>Advanced Cam Scan</cp:lastModifiedBy>
            </cp:coreProperties>""".trimIndent()

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outFile))).use { zip ->
            fun addText(name: String, text: String) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(text.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            addText("[Content_Types].xml", contentTypes.toString())
            addText("_rels/.rels", rootRels)
            addText("word/document.xml", document.toString())
            addText("word/_rels/document.xml.rels", docRels.toString())
            addText("word/styles.xml", styles)
            addText("docProps/core.xml", core)
            media.forEach { item ->
                zip.putNextEntry(ZipEntry(item.first))
                item.second.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
    }

    @ReactMethod
    fun createTextExport(
        name: String, title: String, text: String, format: String,
        imagePaths: ReadableArray, includeImages: Boolean, promise: Promise
    ) {
        Thread {
            try {
                val fmt = format.lowercase(Locale.US)
                val out = File(exportDir(), "${safeName(name)}.${if (fmt == "docx") "docx" else "txt"}")
                if (fmt == "docx") {
                    val images = mutableListOf<String>()
                    if (includeImages) {
                        for (i in 0 until imagePaths.size()) imagePaths.getString(i)?.let { images.add(it) }
                    }
                    writeDocx(out, title, text, images)
                } else {
                    out.writeText("$title\n\n$text", Charsets.UTF_8)
                }
                promise.resolve(out.absolutePath)
            } catch (e: Exception) { promise.reject("TEXT_EXPORT_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun createZip(paths: ReadableArray, names: ReadableArray, name: String, promise: Promise) {
        Thread {
            try {
                val out = File(exportDir(), "${safeName(name)}.zip")
                ZipOutputStream(BufferedOutputStream(FileOutputStream(out))).use { zip ->
                    for (i in 0 until paths.size()) {
                        val file = File(paths.getString(i) ?: continue)
                        if (!file.exists()) continue
                        val entryName = if (i < names.size()) names.getString(i) ?: file.name else file.name
                        zip.putNextEntry(ZipEntry(entryName.replace("\\", "/")))
                        file.inputStream().use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
                promise.resolve(out.absolutePath)
            } catch (e: Exception) { promise.reject("ZIP_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun ocrAll(paths: ReadableArray, lang: String, promise: Promise) {
        Thread {
            try {
                val out = Arguments.createArray()
                for (i in 0 until paths.size()) {
                    val path = paths.getString(i) ?: continue
                    out.pushString(runOcr(path, lang))
                }
                promise.resolve(out)
            } catch (e: Exception) { promise.reject("OCR_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun shareFiles(paths: ReadableArray, mime: String, promise: Promise) {
        try {
            val uris = ArrayList<Uri>()
            for (i in 0 until paths.size()) {
                val file = File(paths.getString(i) ?: continue)
                uris.add(FileProvider.getUriForFile(reactContext, "com.scanmaster.fileprovider", file))
            }
            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uris[0])
                }
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = mime
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                }
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            val chooser = Intent.createChooser(intent, "مشاركة").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            reactContext.startActivity(chooser)
            promise.resolve(true)
        } catch (e: Exception) { promise.reject("SHARE_FAILED", e.message, e) }
    }

    @ReactMethod
    fun saveToDownloads(path: String, mime: String, name: String, promise: Promise) {
        Thread {
            try {
                val source = File(path)
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.RELATIVE_PATH, "Download/AdvancedCamScan")
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val uri = reactContext.contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("تعذر الحفظ في التنزيلات")
                    reactContext.contentResolver.openOutputStream(uri)?.use { output ->
                        source.inputStream().use { it.copyTo(output) }
                    }
                    values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
                    reactContext.contentResolver.update(uri, values, null, null)
                } else {
                    val dir = File(reactContext.getExternalFilesDir(null), "exports").apply { mkdirs() }
                    source.copyTo(File(dir, name), overwrite = true)
                }
                promise.resolve(true)
            } catch (e: Exception) { promise.reject("DOWNLOAD_FAILED", e.message, e) }
        }.start()
    }

    @ReactMethod
    fun printPdf(path: String, name: String, promise: Promise) {
        try {
            val activity = currentActivity ?: throw IllegalStateException("لا توجد شاشة نشطة")
            val file = File(path)
            val adapter = object : PrintDocumentAdapter() {
                override fun onLayout(
                    oldAttributes: PrintAttributes?, newAttributes: PrintAttributes?,
                    cancellationSignal: android.os.CancellationSignal?,
                    callback: LayoutResultCallback?, extras: android.os.Bundle?
                ) {
                    val info = PrintDocumentInfo.Builder(name)
                        .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
                        .build()
                    callback?.onLayoutFinished(info, true)
                }

                override fun onWrite(
                    pages: Array<out PageRange>?, destination: ParcelFileDescriptor?,
                    cancellationSignal: android.os.CancellationSignal?,
                    callback: WriteResultCallback?
                ) {
                    try {
                        FileInputStream(file).use { input ->
                            FileOutputStream(destination!!.fileDescriptor).use { output ->
                                input.copyTo(output)
                            }
                        }
                        callback?.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
                    } catch (e: Exception) {
                        callback?.onWriteFailed(e.message)
                    }
                }
            }
            val manager = activity.getSystemService(Context.PRINT_SERVICE) as PrintManager
            manager.print(name, adapter, PrintAttributes.Builder().build())
            promise.resolve(true)
        } catch (e: Exception) { promise.reject("PRINT_FAILED", e.message, e) }
    }

    @ReactMethod
    fun hashText(text: String, promise: Promise) {
        try {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("AdvancedCamScan:$text".toByteArray(Charsets.UTF_8))
            promise.resolve(digest.joinToString("") { "%02x".format(it) })
        } catch (e: Exception) { promise.reject("HASH_FAILED", e.message, e) }
    }

    @ReactMethod
    fun imageInfo(path: String, promise: Promise) {
        try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            val out = Arguments.createMap()
            out.putInt("width", opts.outWidth)
            out.putInt("height", opts.outHeight)
            out.putDouble("size", File(path).length().toDouble())
            promise.resolve(out)
        } catch (e: Exception) { promise.reject("INFO_FAILED", e.message, e) }
    }


    // ---------- v4.8: searchable PDF, OCR correction, WebDAV/Inbox, eSCL ----------

    /**
     * Structured OCR for one page as JSON:
     * {text, lines:[{text, confidence, words:[{t,c,x,y,w,h}]}]}
     * PP-OCRv5 word boxes when available; otherwise fallback engines give
     * plain text split into words stacked at the top (still correctable).
     */
    @ReactMethod
    fun ocrStructured(path: String, lang: String, promise: Promise) {
        Thread {
            try {
                var lines: List<PpOcrEngine.OcrLine>? = null
                try {
                    PpOcrEngine.init(reactContext)
                    val bmp = loadBitmap(path, 2600)
                    lines = PpOcrEngine.ocrStructured(bmp, lang)
                } catch (t: Throwable) {
                    lines = null
                }
                val root = org.json.JSONObject()
                if (!lines.isNullOrEmpty()) {
                    val linesArr = org.json.JSONArray()
                    val textSb = StringBuilder()
                    for (line in lines) {
                        val lo = org.json.JSONObject()
                        lo.put("text", line.text)
                        lo.put("confidence", line.confidence.toDouble())
                        val wordsArr = org.json.JSONArray()
                        for (w in line.words) {
                            wordsArr.put(org.json.JSONObject()
                                .put("t", w.text)
                                .put("c", w.confidence.toDouble())
                                .put("x", w.x.toDouble()).put("y", w.y.toDouble())
                                .put("w", w.w.toDouble()).put("h", w.h.toDouble()))
                        }
                        lo.put("words", wordsArr)
                        linesArr.put(lo)
                        if (textSb.isNotEmpty()) textSb.append("\n")
                        textSb.append(line.text)
                    }
                    root.put("text", textSb.toString())
                    root.put("lines", linesArr)
                    root.put("engine", "ppocr")
                } else {
                    val text = runOcr(path, lang)
                    root.put("text", text)
                    root.put("lines", plainTextLinesJson(text))
                    root.put("engine", "fallback")
                }
                promise.resolve(root.toString())
            } catch (t: Throwable) {
                promise.reject("OCR_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    /** Plain text -> synthetic line/word boxes (fallback OCR engines). */
    private fun plainTextLinesJson(text: String): org.json.JSONArray {
        val linesArr = org.json.JSONArray()
        val rawLines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val lineH = if (rawLines.isEmpty()) 0.03 else min(0.04, 0.9 / rawLines.size)
        rawLines.forEachIndexed { li, lineText ->
            val words = lineText.split(Regex("\\s+")).filter { it.isNotEmpty() }
            val rtl = lineText.any { it.code in 0x0600..0x06FF }
            val wordsArr = org.json.JSONArray()
            words.forEachIndexed { wi, word ->
                val frac = if (words.isEmpty()) 0.0 else wi.toDouble() / words.size
                val x = if (rtl) 1.0 - frac - 1.0 / max(1, words.size) else frac
                wordsArr.put(org.json.JSONObject()
                    .put("t", word).put("c", 0.5)
                    .put("x", x.coerceIn(0.0, 0.98))
                    .put("y", (0.03 + li * lineH).coerceIn(0.0, 0.96))
                    .put("w", (1.0 / max(1, words.size)).coerceIn(0.01, 1.0))
                    .put("h", lineH))
            }
            linesArr.put(org.json.JSONObject()
                .put("text", lineText).put("confidence", 0.5).put("words", wordsArr))
        }
        return linesArr
    }

    /**
     * Searchable PDF (invisible OCR text layer over the page image) with
     * optional real AES-128 password encryption.
     * [correctedJson]: "" or JSON array per page:
     *   [{text, words:[{t,c,x,y,w,h}]}] — user-corrected OCR wins over a
     *   fresh OCR pass. When [searchable] is false and no password is set
     *   this still produces a clean image PDF through the same writer.
     */
    @ReactMethod
    fun makeSearchablePdf(
        paths: ReadableArray, name: String, pageSize: String, quality: String,
        orientation: String, marginMm: Double, watermark: String,
        searchable: Boolean, password: String, correctedJson: String,
        lang: String, promise: Promise
    ) {
        Thread {
            try {
                val corrected: org.json.JSONArray? = try {
                    if (correctedJson.isBlank()) null else org.json.JSONArray(correctedJson)
                } catch (t: Throwable) { null }
                val maxDim = when (quality.lowercase(Locale.US)) {
                    "small" -> 1050; "medium" -> 1550; else -> 2300
                }
                val jpegQuality = when (quality.lowercase(Locale.US)) {
                    "small" -> 68; "medium" -> 82; else -> 92
                }
                val pages = ArrayList<PdfExport.Page>()
                val bitmaps = ArrayList<Bitmap>()
                for (i in 0 until paths.size()) {
                    val path = paths.getString(i) ?: continue
                    var bmp = loadBitmap(path, maxDim)
                    bitmaps.add(bmp)
                    val landscape = orientation == "landscape" ||
                        (orientation == "auto" && bmp.width > bmp.height)
                    val (pageW, pageH) = pageDimensions(pageSize, landscape)
                    var words: List<PdfExport.Word> = emptyList()
                    if (searchable) {
                        val correctedPage = corrected?.optJSONObject(i)
                        val correctedWords = correctedPage?.optJSONArray("words")
                        if (correctedWords != null && correctedWords.length() > 0) {
                            val list = ArrayList<PdfExport.Word>()
                            for (j in 0 until correctedWords.length()) {
                                val w = correctedWords.optJSONObject(j) ?: continue
                                val t = w.optString("t")
                                if (t.isBlank()) continue
                                list.add(PdfExport.Word(
                                    t, w.optDouble("c", 1.0).toFloat(),
                                    w.optDouble("x", 0.0).toFloat(),
                                    w.optDouble("y", 0.0).toFloat(),
                                    w.optDouble("w", 0.05).toFloat(),
                                    w.optDouble("h", 0.02).toFloat()
                                ))
                            }
                            words = list
                        } else if (correctedPage != null &&
                            correctedPage.optString("text").isNotBlank()) {
                            words = wordsFromPlainText(correctedPage.optString("text"))
                        } else {
                            words = ocrWordsForPage(path, bmp, lang)
                        }
                    }
                    pages.add(PdfExport.Page(
                        bmp, words, pageW, pageH,
                        (marginMm.coerceIn(0.0, 30.0) * 72.0 / 25.4).toFloat()
                    ))
                }
                val dir = File(reactContext.filesDir, "pdfs").apply { mkdirs() }
                val out = File(dir, "${safeName(name)}.pdf")
                PdfExport.write(
                    reactContext, pages, name, watermark, password, jpegQuality, out
                )
                for (b in bitmaps) try { b.recycle() } catch (t: Throwable) {}
                promise.resolve(out.absolutePath)
            } catch (t: Throwable) {
                promise.reject("PDF_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    private fun wordsFromPlainText(text: String): List<PdfExport.Word> {
        val out = ArrayList<PdfExport.Word>()
        val lines = plainTextLinesJson(text)
        for (i in 0 until lines.length()) {
            val words = lines.optJSONObject(i)?.optJSONArray("words") ?: continue
            for (j in 0 until words.length()) {
                val w = words.optJSONObject(j) ?: continue
                out.add(PdfExport.Word(
                    w.optString("t"), 0.5f,
                    w.optDouble("x").toFloat(), w.optDouble("y").toFloat(),
                    w.optDouble("w").toFloat(), w.optDouble("h").toFloat()
                ))
            }
        }
        return out
    }

    private fun ocrWordsForPage(path: String, bmp: Bitmap, lang: String): List<PdfExport.Word> {
        try {
            PpOcrEngine.init(reactContext)
            val lines = PpOcrEngine.ocrStructured(bmp, lang)
            if (!lines.isNullOrEmpty()) {
                return lines.flatMap { line ->
                    line.words.map { w ->
                        PdfExport.Word(w.text, w.confidence, w.x, w.y, w.w, w.h)
                    }
                }
            }
        } catch (t: Throwable) {
            // fall through to plain-text OCR
        }
        return try {
            wordsFromPlainText(runOcr(path, lang))
        } catch (t: Throwable) {
            emptyList()
        }
    }

    // ---- WebDAV ----
    @ReactMethod
    fun webDavInfo(promise: Promise) {
        try { promise.resolve(SyncScan.webDavInfo(reactContext).toString()) }
        catch (t: Throwable) { promise.reject("WEBDAV_FAILED", t.message, t as? Exception) }
    }

    @ReactMethod
    fun webDavSave(url: String, user: String, password: String, promise: Promise) {
        Thread {
            try {
                SyncScan.saveWebDav(reactContext, url, user, password)
                promise.resolve(SyncScan.webDavInfo(reactContext).toString())
            } catch (t: Throwable) {
                promise.reject("WEBDAV_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    @ReactMethod
    fun webDavClear(promise: Promise) {
        try {
            SyncScan.clearWebDav(reactContext)
            promise.resolve(true)
        } catch (t: Throwable) { promise.reject("WEBDAV_FAILED", t.message, t as? Exception) }
    }

    @ReactMethod
    fun webDavTest(url: String, user: String, password: String, promise: Promise) {
        Thread {
            try {
                // Empty password field = use the securely stored one.
                val pass = if (password.isNotEmpty()) password
                    else SyncScan.webDavConfig(reactContext).third
                promise.resolve(SyncScan.webDavTest(url, user, pass))
            } catch (t: Throwable) {
                promise.reject("WEBDAV_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    @ReactMethod
    fun webDavUpload(path: String, name: String, mime: String, promise: Promise) {
        Thread {
            try {
                promise.resolve(SyncScan.webDavUpload(reactContext, File(path), name, mime))
            } catch (t: Throwable) {
                promise.reject("WEBDAV_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    // ---- auto-save / Inbox folder ----
    @ReactMethod
    fun pickFolder(promise: Promise) {
        val activity = currentActivity ?: run {
            promise.reject("NO_ACTIVITY", "لا توجد شاشة نشطة"); return
        }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        pendingPromise = promise; pendingKind = "folder"
        activity.startActivityForResult(intent, REQ_FOLDER)
    }

    @ReactMethod
    fun folderInfo(promise: Promise) {
        try {
            val info = SyncScan.folderInfo(reactContext)
            Thread {
                try {
                    info.put("pending", SyncScan.inboxPendingCount(reactContext))
                } catch (t: Throwable) {
                    info.put("pending", 0)
                }
                promise.resolve(info.toString())
            }.start()
        } catch (t: Throwable) { promise.reject("FOLDER_FAILED", t.message, t as? Exception) }
    }

    @ReactMethod
    fun clearFolder(promise: Promise) {
        try {
            SyncScan.clearFolder(reactContext)
            promise.resolve(true)
        } catch (t: Throwable) { promise.reject("FOLDER_FAILED", t.message, t as? Exception) }
    }

    @ReactMethod
    fun saveToFolder(path: String, name: String, mime: String, promise: Promise) {
        Thread {
            try {
                promise.resolve(SyncScan.saveToFolder(reactContext, File(path), name, mime))
            } catch (t: Throwable) {
                promise.reject("FOLDER_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    @ReactMethod
    fun importInbox(promise: Promise) {
        Thread {
            try {
                promise.resolve(SyncScan.importInbox(reactContext).toString())
            } catch (t: Throwable) {
                promise.reject("INBOX_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    // ---- eSCL / AirScan network scanner ----
    @ReactMethod
    fun esclDiscover(promise: Promise) {
        Thread {
            try {
                val scanners = SyncScan.esclDiscover(reactContext)
                val arr = org.json.JSONArray()
                for (sc in scanners) {
                    arr.put(org.json.JSONObject()
                        .put("name", sc.name).put("baseUrl", sc.baseUrl))
                }
                promise.resolve(arr.toString())
            } catch (t: Throwable) {
                promise.reject("ESCL_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    @ReactMethod
    fun esclCapabilities(baseOrHost: String, promise: Promise) {
        Thread {
            try {
                val base = SyncScan.esclBaseFromHost(baseOrHost)
                promise.resolve(SyncScan.esclCapabilities(base).toString())
            } catch (t: Throwable) {
                promise.reject("ESCL_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    @ReactMethod
    fun esclScan(
        baseUrl: String, source: String, resolution: Double,
        colorMode: String, duplex: Boolean, promise: Promise
    ) {
        Thread {
            try {
                val pages = SyncScan.esclScan(
                    reactContext, baseUrl, source, resolution.toInt(), colorMode, duplex
                )
                val out = Arguments.createArray()
                for (p in pages) out.pushString(p)
                promise.resolve(out)
            } catch (t: Throwable) {
                promise.reject("ESCL_FAILED", t.message, t as? Exception)
            }
        }.start()
    }


    // ---------- tables (SLANet_plus) + MRZ (ICAO 9303) ----------

    /**
     * Table extraction as JSON string:
     * {found, engine, score, rows, cols, rtl, html, grid:[[text]],
     *  cells:[{row,col,rowSpan,colSpan,header,text,x,y,w,h}]}
     * SLANet_plus structure + PP-OCRv5 words; geometric OCR fallback when
     * the model is unavailable. found=false when no real table is present.
     */
    @ReactMethod
    fun extractTable(path: String, lang: String, promise: Promise) {
        Thread {
            try {
                TableEngine.init(reactContext)
                val bmp = loadBitmap(path, 2600)
                val result = TableEngine.extract(bmp, lang)
                promise.resolve(TableEngine.toJson(result))
            } catch (t: Throwable) {
                promise.reject("TABLE_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    /**
     * Same as extractTable, plus writes a real .xlsx (merged spans, header
     * style, RTL for Arabic) into the exports cache; JSON gains xlsxPath
     * ("" when no table was found or the write failed).
     */
    @ReactMethod
    fun extractTableToExcel(path: String, lang: String, name: String, promise: Promise) {
        Thread {
            try {
                TableEngine.init(reactContext)
                val bmp = loadBitmap(path, 2600)
                val result = TableEngine.extract(bmp, lang)
                var xlsxPath = ""
                if (result.found) {
                    val out = File(exportDir(), "${safeName(name)}.xlsx")
                    val ok = ExcelExport.writeXlsx(
                        out, TableEngine.toExcelCells(result),
                        safeName(name), result.rtl
                    )
                    if (ok) xlsxPath = out.absolutePath
                }
                promise.resolve(TableEngine.toJson(result, xlsxPath))
            } catch (t: Throwable) {
                promise.reject("TABLE_EXCEL_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    /**
     * Passport / ID MRZ from a page image as JSON string (see MrzParser):
     * {found, format, documentType, issuingCountry, surname, givenNames,
     *  documentNumber, nationality, dateOfBirth, dateOfBirthIso, sex,
     *  expiryDate, expiryDateIso, optionalData, valid, score,
     *  checks:[{name,expected,actual,ok}], rawLines, correctedLines,
     *  corrections}
     * English OCR on the full page plus a bottom-strip retry (MRZ sits at
     * the bottom); the better-scoring parse wins.
     */
    @ReactMethod
    fun readMrz(path: String, promise: Promise) {
        Thread {
            try {
                PpOcrEngine.init(reactContext)
                val bmp = loadBitmap(path, 2600)
                var best = MrzParser.parse(ocrPlainText(bmp))
                if (!best.valid) {
                    try {
                        val stripH = (bmp.height * 0.42f).toInt().coerceAtLeast(1)
                        val strip = Bitmap.createBitmap(
                            bmp, 0, bmp.height - stripH, bmp.width, stripH
                        )
                        val retry = MrzParser.parse(ocrPlainText(strip))
                        if (retry.valid || retry.score > best.score) best = retry
                    } catch (t: Throwable) {
                    }
                }
                if (!best.found) {
                    val fallback = MrzParser.parse(runOcr(path, "eng"))
                    if (fallback.valid || fallback.score > best.score) best = fallback
                }
                promise.resolve(MrzParser.toJson(best))
            } catch (t: Throwable) {
                promise.reject("MRZ_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    /** Parse MRZ from raw OCR text (same JSON as readMrz). */
    @ReactMethod
    fun parseMrzText(text: String, promise: Promise) {
        Thread {
            try {
                promise.resolve(MrzParser.toJson(MrzParser.parse(text)))
            } catch (t: Throwable) {
                promise.reject("MRZ_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    /** PP-OCRv5 plain text for one bitmap ("" on any failure). */
    private fun ocrPlainText(bmp: Bitmap): String {
        return try {
            PpOcrEngine.ocr(bmp, "eng") ?: ""
        } catch (t: Throwable) {
            ""
        }
    }


    // ---------- AI shadow removal (GCDRNet) + classical magic eraser ----------

    /** GCDRNet shadow removal; falls back to the classical shadow mode. */
    @ReactMethod
    fun aiShadow(path: String, strength: Double, promise: Promise) {
        Thread {
            try {
                GcdrShadow.init(reactContext)
                val src = loadBitmap(path)
                val out = GcdrShadow.enhance(src, strength.toFloat())
                    ?: enhanceModeBitmap(src, "shadow", 0.95f)
                promise.resolve(saveBitmap(out, "aishadow"))
            } catch (t: Throwable) {
                promise.reject("AI_SHADOW_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    /** Classical magic eraser over normalized rects [[x0,y0,x1,y1], ...]. */
    @ReactMethod
    fun magicEraseRects(path: String, rects: ReadableArray, promise: Promise) {
        Thread {
            try {
                val list = (0 until rects.size()).map { i ->
                    val r = rects.getArray(i)!!
                    floatArrayOf(
                        r.getDouble(0).toFloat(), r.getDouble(1).toFloat(),
                        r.getDouble(2).toFloat(), r.getDouble(3).toFloat()
                    )
                }
                val out = MagicEraser.eraseRects(loadBitmap(path), list)
                    ?: throw IllegalStateException("لم يتم تحديد أي منطقة للمحو")
                promise.resolve(saveBitmap(out, "erased"))
            } catch (t: Throwable) {
                promise.reject("ERASE_FAILED", t.message, t as? Exception)
            }
        }.start()
    }

    companion object {
        private const val REQ_SCAN = 7301
        private const val REQ_PICK = 7302
        private const val REQ_PICK_PDF = 7303
        private const val REQ_SCANNER = 7304
        private const val REQ_FOLDER = 7305
    }
}
