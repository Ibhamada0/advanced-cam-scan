package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.facebook.react.bridge.Arguments
import com.facebook.react.bridge.WritableMap
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Optional on-device visual-understanding pack (v4.10):
 * LiquidAI LFM2.5-VL-450M GGUF (Q4_K_M) + mmproj (Q8_0), downloaded
 * ONCE by explicit user action from the official Hugging Face repo
 * LiquidAI/LFM2.5-VL-450M-GGUF — never bundled in the APK, never
 * downloaded at launch. Inference is fully offline afterwards
 * (llama.rn / llama.cpp, arm64 only).
 *
 * Model license: LFM Open License v1.0 (Liquid AI) — see README and
 * the in-app About screen. Engine: llama.rn (MIT).
 *
 * Download is resumable (HTTP Range on a .part file), each file is
 * SHA-256 verified against the pinned official hash before it is
 * renamed into place, and the pack can be deleted from Settings.
 */
object VisionPack {

    private const val TAG = "VisionPack"
    private const val PREFS = "vision_pack"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_VERIFIED = "verified_v1"

    data class PackFile(
        val key: String,
        val fileName: String,
        val url: String,
        val sha256: String,
        val approxBytes: Long
    )

    // Official files + pinned SHA-256 (LiquidAI/LFM2.5-VL-450M-GGUF).
    val FILES = listOf(
        PackFile(
            "model",
            "LFM2.5-VL-450M-Q4_K_M.gguf",
            "https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF/resolve/main/LFM2.5-VL-450M-Q4_K_M.gguf",
            "1093f1331319199bbcacdbd7ecc9aa6e5678db6b55073948d0f508be90c8ab68",
            229_000_000L
        ),
        PackFile(
            "mmproj",
            "mmproj-LFM2.5-VL-450m-Q8_0.gguf",
            "https://huggingface.co/LiquidAI/LFM2.5-VL-450M-GGUF/resolve/main/mmproj-LFM2.5-VL-450m-Q8_0.gguf",
            "ebfc428baa37efad8bae93864f914b2634a09009f91ad59f974fe1a1565d8561",
            103_000_000L
        )
    )
    val TOTAL_APPROX_BYTES: Long = FILES.sumOf { it.approxBytes }

    @Volatile var downloading = false
        private set
    @Volatile private var cancelRequested = false
    @Volatile private var activeConnection: HttpURLConnection? = null

    fun isArm64(): Boolean =
        Build.SUPPORTED_ABIS?.any { it == "arm64-v8a" } == true

    private fun dir(context: Context): File =
        File(context.filesDir, "models/lfm25vl").apply { mkdirs() }

    fun fileFor(context: Context, key: String): File {
        val pf = FILES.first { it.key == key }
        return File(dir(context), pf.fileName)
    }

    private fun partFor(context: Context, pf: PackFile): File =
        File(dir(context), pf.fileName + ".part")

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun isVerifiedFlag(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_VERIFIED, false)

    private fun setVerifiedFlag(context: Context, v: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_VERIFIED, v).apply()
    }

    /** All final files present (hash was verified at download time). */
    fun isInstalled(context: Context): Boolean =
        FILES.all { File(dir(context), it.fileName).length() > 1_000_000L }

    fun statusMap(context: Context): WritableMap {
        val d = dir(context)
        var downloaded = 0L
        var installedBytes = 0L
        for (pf in FILES) {
            val fin = File(d, pf.fileName)
            val part = partFor(context, pf)
            if (fin.exists()) {
                downloaded += fin.length()
                installedBytes += fin.length()
            } else if (part.exists()) {
                downloaded += part.length()
            }
        }
        val installed = isInstalled(context)
        return Arguments.createMap().apply {
            putBoolean("arm64", isArm64())
            putBoolean("installed", installed)
            putBoolean("verified", installed && isVerifiedFlag(context))
            putBoolean("enabled", isEnabled(context))
            putBoolean("downloading", downloading)
            putDouble("downloadedBytes", downloaded.toDouble())
            putDouble("installedBytes", installedBytes.toDouble())
            putDouble("totalApproxBytes", TOTAL_APPROX_BYTES.toDouble())
            putString("modelPath", fileFor(context, "model").absolutePath)
            putString("mmprojPath", fileFor(context, "mmproj").absolutePath)
        }
    }

    fun cancelDownload() {
        cancelRequested = true
        try { activeConnection?.disconnect() } catch (t: Throwable) {}
    }

    fun deletePack(context: Context) {
        cancelDownload()
        val d = dir(context)
        d.listFiles()?.forEach { try { it.delete() } catch (t: Throwable) {} }
        setEnabled(context, false)
        setVerifiedFlag(context, false)
        Log.i(TAG, "pack deleted")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Download (resuming .part files) + verify + install. Blocking;
     * call from a worker thread. [onProgress] gets
     * (downloadedBytes, totalApproxBytes, fileKey). Throws with an
     * Arabic, user-facing message on failure; partial .part files are
     * kept for resume except after a hash mismatch (deleted).
     */
    @Synchronized
    fun download(context: Context, onProgress: (Long, Long, String) -> Unit) {
        if (!isArm64()) throw IllegalStateException(
            "الفهم البصري الذكي يحتاج معالج arm64 (64-بت) — جهازك الحالي غير مدعوم")
        if (downloading) throw IllegalStateException("التنزيل شغال بالفعل")
        downloading = true
        cancelRequested = false
        try {
            var doneBefore = 0L
            for (pf in FILES) {
                val fin = File(dir(context), pf.fileName)
                if (fin.exists() && fin.length() > 1_000_000L) {
                    doneBefore += fin.length()
                    onProgress(doneBefore, TOTAL_APPROX_BYTES, pf.key)
                    continue
                }
                downloadOne(context, pf) { fileBytes ->
                    onProgress(doneBefore + fileBytes, TOTAL_APPROX_BYTES, pf.key)
                }
                // Verify before it becomes the installed file.
                val part = partFor(context, pf)
                val actual = sha256(part)
                if (!actual.equals(pf.sha256, ignoreCase = true)) {
                    Log.w(TAG, "sha mismatch ${pf.fileName}: $actual")
                    try { part.delete() } catch (t: Throwable) {}
                    throw IllegalStateException(
                        "بصمة SHA256 لملف ${pf.fileName} غير مطابقة للرسمية — اتحذف الملف، جرّب التنزيل تاني")
                }
                if (fin.exists()) fin.delete()
                if (!part.renameTo(fin)) {
                    part.copyTo(fin, overwrite = true)
                    part.delete()
                }
                doneBefore += fin.length()
                onProgress(doneBefore, TOTAL_APPROX_BYTES, pf.key)
                Log.i(TAG, "installed ${pf.fileName} ${fin.length()} bytes, sha ok")
            }
            setVerifiedFlag(context, true)
        } finally {
            downloading = false
            activeConnection = null
        }
    }

    private fun downloadOne(
        context: Context,
        pf: PackFile,
        onFileProgress: (Long) -> Unit
    ) {
        val part = partFor(context, pf)
        var existing = if (part.exists()) part.length() else 0L
        // A .part larger than the real file can never verify; restart.
        if (existing > pf.approxBytes * 2) {
            part.delete()
            existing = 0L
        }
        var attempt = 0
        while (true) {
            attempt++
            try {
                val conn = (URL(pf.url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 30_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "AdvancedCamScan/4.10")
                    if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
                }
                activeConnection = conn
                val code = conn.responseCode
                val append = existing > 0 && code == HttpURLConnection.HTTP_PARTIAL
                if (code != HttpURLConnection.HTTP_OK && !append) {
                    throw IllegalStateException("خادم التنزيل رد بكود $code لملف ${pf.fileName}")
                }
                if (!append) existing = 0L
                var written = existing
                conn.inputStream.use { input ->
                    FileOutputStream(part, append).use { output ->
                        val buf = ByteArray(256 * 1024)
                        var lastEmit = 0L
                        while (true) {
                            if (cancelRequested) throw InterruptedException("cancelled")
                            val n = input.read(buf)
                            if (n <= 0) break
                            output.write(buf, 0, n)
                            written += n
                            val now = System.currentTimeMillis()
                            if (now - lastEmit > 400) {
                                lastEmit = now
                                onFileProgress(written)
                            }
                        }
                        output.flush()
                    }
                }
                onFileProgress(written)
                return
            } catch (e: InterruptedException) {
                throw IllegalStateException("اتلغى التنزيل — تقدر تستأنف من نفس المكان")
            } catch (e: IllegalStateException) {
                throw e
            } catch (t: Throwable) {
                if (cancelRequested) throw IllegalStateException(
                    "اتلغى التنزيل — تقدر تستأنف من نفس المكان")
                Log.w(TAG, "download ${pf.fileName} attempt $attempt failed: ${t.message}")
                if (attempt >= 3) throw IllegalStateException(
                    "فشل تنزيل ${pf.fileName}: ${t.message} — الجزء المنزّل محفوظ للاستئناف")
                existing = if (part.exists()) part.length() else 0L
                Thread.sleep(1500L * attempt)
            } finally {
                try { activeConnection?.disconnect() } catch (t: Throwable) {}
                activeConnection = null
            }
        }
    }

    /**
     * Downscale a page for the vision model (long side <= 1024,
     * JPEG) into cache and return its path. The original page file
     * is never touched.
     */
    fun prepareImage(context: Context, path: String): String {
        val src = ScanProcessing.loadBitmap(path, 1024, 1_200_000L)
        try {
            val dir = File(context.cacheDir, "vision").apply { mkdirs() }
            val out = File(dir, "page_${System.currentTimeMillis()}.jpg")
            FileOutputStream(out).use { src.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            return out.absolutePath
        } finally {
            src.recycle()
        }
    }
}
