package com.scanmaster

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.net.URLEncoder
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.net.ssl.HttpsURLConnection
import kotlin.math.max
import kotlin.math.min

/**
 * Original implementations for:
 * - WebDAV sync to the user's own server (test connection, upload scans).
 *   The password is stored encrypted with an AndroidKeyStore AES-GCM key,
 *   never in plain text and never logged.
 * - Auto-save / Inbox folder through the Storage Access Framework
 *   (user picks the folder once; no storage permission needed).
 * - Network scanner over eSCL/AirScan: mDNS discovery (_uscan/_uscans),
 *   ScannerCapabilities parsing, ScanJobs with source/resolution/colour/
 *   duplex, NextDocument page download. Manual host entry as fallback.
 *
 * Plain-HTTP LAN endpoints (eSCL, local WebDAV) go through a small raw
 * socket HTTP/1.1 client so the app can keep usesCleartextTraffic=false
 * for everything else; HTTPS uses HttpsURLConnection with system trust.
 */
object SyncScan {

    // ---------------- tiny HTTP client ----------------

    class HttpResp(val status: Int, val headers: Map<String, String>, val body: ByteArray) {
        fun header(name: String): String? = headers[name.lowercase()]
        fun text(): String = String(body, Charsets.UTF_8)
    }

    fun http(
        method: String,
        urlString: String,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        timeoutMs: Int = 20000
    ): HttpResp {
        var url = URL(urlString)
        var currentMethod = method
        var currentBody = body
        repeat(6) { hop ->
            val resp = if (url.protocol.equals("https", true)) {
                httpsOnce(currentMethod, url, headers, currentBody, timeoutMs)
            } else {
                httpOnce(currentMethod, url, headers, currentBody, timeoutMs)
            }
            val location = resp.header("location")
            if (resp.status in intArrayOf(301, 302, 303, 307, 308) && !location.isNullOrBlank() && hop < 5) {
                url = URL(url, location)
                if (resp.status == 303) {
                    currentMethod = "GET"
                    currentBody = null
                }
                // 301/302 on PUT: NAS WebDAV servers redirect to the real
                // collection URL; re-issuing the same method is intended.
            } else {
                return resp
            }
        }
        throw IllegalStateException("too many redirects")
    }

    private fun httpsOnce(
        method: String, url: URL, headers: Map<String, String>,
        body: ByteArray?, timeoutMs: Int
    ): HttpResp {
        val conn = url.openConnection() as HttpsURLConnection
        conn.instanceFollowRedirects = false
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.requestMethod = method
        for ((k, v) in headers) conn.setRequestProperty(k, v)
        if (body != null) {
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(body.size)
            conn.outputStream.use { it.write(body) }
        }
        val status = conn.responseCode
        val stream: InputStream? = try {
            if (status >= 400) conn.errorStream else conn.inputStream
        } catch (t: Throwable) {
            conn.errorStream
        }
        val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
        val map = HashMap<String, String>()
        for ((k, v) in conn.headerFields) {
            if (k != null && v.isNotEmpty()) map[k.lowercase()] = v[0]
        }
        conn.disconnect()
        return HttpResp(status, map, bytes)
    }

    private fun httpOnce(
        method: String, url: URL, headers: Map<String, String>,
        body: ByteArray?, timeoutMs: Int
    ): HttpResp {
        val port = if (url.port > 0) url.port else 80
        Socket().use { socket ->
            socket.connect(InetSocketAddress(url.host, port), timeoutMs)
            socket.soTimeout = timeoutMs
            val path = buildString {
                append(if (url.path.isNullOrEmpty()) "/" else url.path)
                if (!url.query.isNullOrEmpty()) append("?").append(url.query)
            }
            val out: OutputStream = socket.getOutputStream()
            val head = StringBuilder()
            head.append("$method $path HTTP/1.1\r\n")
            head.append("Host: ${url.host}${if (port != 80) ":$port" else ""}\r\n")
            head.append("User-Agent: AdvancedCamScan/4.8\r\n")
            head.append("Connection: close\r\n")
            for ((k, v) in headers) head.append("$k: $v\r\n")
            if (body != null) head.append("Content-Length: ${body.size}\r\n")
            head.append("\r\n")
            out.write(head.toString().toByteArray(Charsets.US_ASCII))
            if (body != null) out.write(body)
            out.flush()

            val input = BufferedInputStream(socket.getInputStream())
            val statusLine = readLine(input) ?: throw IllegalStateException("empty response")
            val status = statusLine.split(" ").getOrNull(1)?.toIntOrNull()
                ?: throw IllegalStateException("bad status line")
            val map = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) {
                    map[line.substring(0, idx).trim().lowercase()] =
                        line.substring(idx + 1).trim()
                }
            }
            val bytes = when {
                status == 204 || status == 304 -> ByteArray(0)
                map["transfer-encoding"]?.contains("chunked", true) == true ->
                    readChunked(input)
                map["content-length"] != null -> {
                    val len = map["content-length"]!!.toIntOrNull() ?: 0
                    readExactly(input, len)
                }
                else -> input.readBytes()
            }
            return HttpResp(status, map, bytes)
        }
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        var prev = -1
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) {
                if (prev == '\r'.code && sb.isNotEmpty()) sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(c.toChar())
            prev = c
            if (sb.length > 16384) return sb.toString()
        }
    }

    private fun readExactly(input: InputStream, len: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16384)
        var remaining = len
        while (remaining > 0) {
            val n = input.read(buf, 0, min(buf.size, remaining))
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readLine(input) ?: break
            val size = sizeLine.trim().substringBefore(';').toIntOrNull(16) ?: break
            if (size <= 0) {
                // consume trailers
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                }
                break
            }
            out.write(readExactly(input, size))
            readLine(input) // trailing CRLF
        }
        return out.toByteArray()
    }

    // ---------------- secure credential store ----------------

    private const val PREFS = "syncscan"
    private const val KEY_ALIAS = "acs_webdav_key"

    private fun secretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build()
        )
        return gen.generateKey()
    }

    fun saveWebDav(context: Context, url: String, user: String, password: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        editor.putString("dav_url", url.trim())
        editor.putString("dav_user", user.trim())
        if (password.isNotEmpty()) {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
            editor.putString(
                "dav_pass",
                Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                    Base64.encodeToString(encrypted, Base64.NO_WRAP)
            )
        }
        editor.apply()
    }

    fun clearWebDav(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("dav_url").remove("dav_user").remove("dav_pass").apply()
    }

    fun webDavConfig(context: Context): Triple<String, String, String> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val url = prefs.getString("dav_url", "") ?: ""
        val user = prefs.getString("dav_user", "") ?: ""
        var password = ""
        val stored = prefs.getString("dav_pass", "") ?: ""
        if (stored.contains(":")) {
            try {
                val parts = stored.split(":", limit = 2)
                val iv = Base64.decode(parts[0], Base64.NO_WRAP)
                val data = Base64.decode(parts[1], Base64.NO_WRAP)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
                password = String(cipher.doFinal(data), Charsets.UTF_8)
            } catch (t: Throwable) {
                password = ""
            }
        }
        return Triple(url, user, password)
    }

    fun webDavInfo(context: Context): JSONObject {
        val (url, user, password) = webDavConfig(context)
        return JSONObject()
            .put("url", url)
            .put("user", user)
            .put("hasPassword", password.isNotEmpty())
    }

    // ---------------- WebDAV ----------------

    private fun basicAuth(user: String, password: String): String =
        "Basic " + Base64.encodeToString(
            "$user:$password".toByteArray(Charsets.UTF_8), Base64.NO_WRAP
        )

    private fun normalizeDavUrl(url: String): String {
        var u = url.trim()
        if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
            u = "https://$u"
        }
        if (!u.endsWith("/")) u += "/"
        return u
    }

    /** Returns a human-readable (Arabic) result; throws on failure. */
    fun webDavTest(url: String, user: String, password: String): String {
        val base = normalizeDavUrl(url)
        val resp = http(
            "PROPFIND", base,
            mapOf(
                "Authorization" to basicAuth(user, password),
                "Depth" to "0",
                "Content-Type" to "application/xml; charset=utf-8"
            ),
            """<?xml version="1.0"?><propfind xmlns="DAV:"><prop><displayname/></prop></propfind>"""
                .toByteArray(Charsets.UTF_8),
            15000
        )
        return when (resp.status) {
            200, 207 -> "الاتصال ناجح — الخادم رد بـ ${resp.status}"
            401, 403 -> throw IllegalStateException("بيانات الدخول مرفوضة (${resp.status}) — راجع المستخدم وكلمة المرور")
            404 -> throw IllegalStateException("المسار غير موجود على الخادم (404) — راجع رابط المجلد")
            else -> throw IllegalStateException("رد غير متوقع من الخادم: ${resp.status}")
        }
    }

    /** Upload one file into the configured collection. Returns remote URL. */
    fun webDavUpload(
        context: Context, file: File, remoteName: String, mime: String
    ): String {
        val (url, user, password) = webDavConfig(context)
        require(url.isNotBlank()) { "WebDAV غير مهيأ — أدخل الرابط من الإعدادات أولًا" }
        val base = normalizeDavUrl(url)
        val encodedName = URLEncoder.encode(remoteName, "UTF-8")
            .replace("+", "%20")
        val target = base + encodedName
        val bytes = file.readBytes()
        val resp = http(
            "PUT", target,
            mapOf(
                "Authorization" to basicAuth(user, password),
                "Content-Type" to mime
            ),
            bytes, 60000
        )
        if (resp.status !in intArrayOf(200, 201, 204)) {
            throw IllegalStateException(
                when (resp.status) {
                    401, 403 -> "بيانات دخول WebDAV مرفوضة (${resp.status})"
                    404, 409 -> "مجلد الرفع غير موجود على الخادم (${resp.status}) — أنشئه أولًا أو راجع الرابط"
                    507 -> "مساحة الخادم ممتلئة (507)"
                    else -> "فشل الرفع: رد الخادم ${resp.status}"
                }
            )
        }
        return target
    }

    // ---------------- auto-save / Inbox folder (SAF) ----------------

    fun saveFolder(context: Context, treeUri: Uri, name: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("folder_uri", treeUri.toString())
            .putString("folder_name", name)
            .apply()
    }

    fun folderInfo(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject()
            .put("uri", prefs.getString("folder_uri", "") ?: "")
            .put("name", prefs.getString("folder_name", "") ?: "")
    }

    private fun folderTreeUri(context: Context): Uri? {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("folder_uri", "") ?: ""
        return if (raw.isBlank()) null else Uri.parse(raw)
    }

    fun clearFolder(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("folder_uri").remove("folder_name").apply()
    }

    /** Copy a file into the picked folder. Returns the display name. */
    fun saveToFolder(context: Context, file: File, name: String, mime: String): String {
        val tree = folderTreeUri(context)
            ?: throw IllegalStateException("لم يُختر مجلد حفظ بعد — اختره من الإعدادات")
        val treeDocId = DocumentsContract.getTreeDocumentId(tree)
        val parentUri = DocumentsContract.buildDocumentUriUsingTree(tree, treeDocId)
        val docUri = DocumentsContract.createDocument(
            context.contentResolver, parentUri, mime, name
        ) ?: throw IllegalStateException("تعذر إنشاء الملف داخل المجلد المختار")
        context.contentResolver.openOutputStream(docUri)?.use { out ->
            file.inputStream().use { it.copyTo(out) }
        } ?: throw IllegalStateException("تعذر الكتابة داخل المجلد المختار")
        return name
    }

    private data class InboxItem(
        val docUri: Uri, val name: String, val mime: String,
        val size: Long, val modified: Long
    )

    private fun inboxItems(context: Context): List<InboxItem> {
        val tree = folderTreeUri(context) ?: return emptyList()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            tree, DocumentsContract.getTreeDocumentId(tree)
        )
        val items = ArrayList<InboxItem>()
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val docId = cursor.getString(0) ?: continue
                val name = cursor.getString(1) ?: continue
                val mime = cursor.getString(2) ?: ""
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                val modified = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                val isPdf = mime == "application/pdf" || name.lowercase().endsWith(".pdf")
                val isImage = mime.startsWith("image/")
                if (!isPdf && !isImage) continue
                items.add(
                    InboxItem(
                        DocumentsContract.buildDocumentUriUsingTree(tree, docId),
                        name, mime, size, modified
                    )
                )
            }
        }
        return items.sortedBy { it.modified }
    }

    private fun inboxSeenKey(item: InboxItem): String =
        "${item.name}|${item.size}|${item.modified}"

    /** Count of not-yet-imported PDFs/images waiting in the Inbox folder. */
    fun inboxPendingCount(context: Context): Int {
        val seen = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet("inbox_seen", emptySet()) ?: emptySet()
        return inboxItems(context).count { inboxSeenKey(it) !in seen }
    }

    /**
     * Import new Inbox files: images copied as pages, PDFs rendered page
     * by page. Returns JSON [{title, pages:[paths]}] and marks them seen
     * so the same file is not imported twice.
     */
    fun importInbox(context: Context): JSONArray {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = HashSet(prefs.getStringSet("inbox_seen", emptySet()) ?: emptySet())
        val dir = File(context.cacheDir, "inbox").apply { mkdirs() }
        val result = JSONArray()
        for (item in inboxItems(context)) {
            val key = inboxSeenKey(item)
            if (key in seen) continue
            try {
                val pages = ArrayList<String>()
                val isPdf = item.mime == "application/pdf" ||
                    item.name.lowercase().endsWith(".pdf")
                if (isPdf) {
                    val tmp = File(dir, "inbox_${System.currentTimeMillis()}.pdf")
                    context.contentResolver.openInputStream(item.docUri)?.use { input ->
                        tmp.outputStream().use { input.copyTo(it) }
                    } ?: continue
                    val fd = ParcelFileDescriptor.open(tmp, ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = PdfRenderer(fd)
                    val count = min(renderer.pageCount, 100)
                    for (i in 0 until count) {
                        val page = renderer.openPage(i)
                        val scale = max(1f, 2000f / max(1, page.width))
                        val bmp = Bitmap.createBitmap(
                            (page.width * scale).toInt().coerceAtLeast(1),
                            (page.height * scale).toInt().coerceAtLeast(1),
                            Bitmap.Config.ARGB_8888
                        )
                        bmp.eraseColor(android.graphics.Color.WHITE)
                        page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        page.close()
                        val out = File(dir, "inbox_${System.currentTimeMillis()}_$i.jpg")
                        out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                        bmp.recycle()
                        pages.add(out.absolutePath)
                    }
                    renderer.close()
                    fd.close()
                    tmp.delete()
                } else {
                    val ext = item.name.substringAfterLast('.', "jpg").lowercase()
                    val out = File(dir, "inbox_${System.currentTimeMillis()}.$ext")
                    context.contentResolver.openInputStream(item.docUri)?.use { input ->
                        out.outputStream().use { input.copyTo(it) }
                    } ?: continue
                    pages.add(out.absolutePath)
                }
                if (pages.isNotEmpty()) {
                    result.put(
                        JSONObject()
                            .put("title", item.name.substringBeforeLast('.'))
                            .put("pages", JSONArray(pages))
                    )
                    seen.add(key)
                }
            } catch (t: Throwable) {
                // One unreadable file must not block the rest of the Inbox.
            }
        }
        prefs.edit().putStringSet("inbox_seen", seen).apply()
        return result
    }

    // ---------------- eSCL / AirScan network scanner ----------------

    data class EsclScanner(val name: String, val baseUrl: String)

    fun esclDiscover(context: Context, timeoutMs: Long = 4500): List<EsclScanner> {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = LinkedHashMap<String, EsclScanner>()
        val latch = CountDownLatch(2)
        var multicastLock: WifiManager.MulticastLock? = null
        try {
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifi?.createMulticastLock("acs-escl")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
        }
        fun listener(): NsdManager.DiscoveryListener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onDiscoveryStopped(serviceType: String) { latch.countDown() }
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    latch.countDown()
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    try {
                        nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {}
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                try {
                                    val host = info.host?.hostAddress ?: return
                                    val port = info.port
                                    val secure = info.serviceType.contains("_uscans")
                                    val scheme = if (secure) "https" else "http"
                                    val rs = info.attributes["rs"]?.let {
                                        String(it, Charsets.UTF_8)
                                    }?.trim('/')
                                    val path = when {
                                        rs.isNullOrBlank() -> ""
                                        rs.endsWith("eSCL", true) -> "/$rs"
                                        else -> "/$rs"
                                    }
                                    val base = "$scheme://$host:$port$path"
                                    synchronized(found) {
                                        found[base] = EsclScanner(info.serviceName ?: host, base)
                                    }
                                } catch (t: Throwable) {
                                }
                            }
                        })
                    } catch (t: Throwable) {
                    }
                }
            }
        val listeners = listOf(listener(), listener())
        try {
            nsd.discoverServices("_uscan._tcp", NsdManager.PROTOCOL_DNS_SD, listeners[0])
        } catch (t: Throwable) {
            latch.countDown()
        }
        try {
            nsd.discoverServices("_uscans._tcp", NsdManager.PROTOCOL_DNS_SD, listeners[1])
        } catch (t: Throwable) {
            latch.countDown()
        }
        Thread.sleep(timeoutMs)
        for (l in listeners) {
            try { nsd.stopServiceDiscovery(l) } catch (t: Throwable) {}
        }
        latch.await(1500, TimeUnit.MILLISECONDS)
        try { multicastLock?.release() } catch (t: Throwable) {}
        return synchronized(found) { found.values.toList() }
    }

    /** Normalize a user-typed host (192.168.1.50, host:8080, full URL). */
    fun esclBaseFromHost(input: String): String {
        var s = input.trim().trimEnd('/')
        if (s.isBlank()) throw IllegalArgumentException("اكتب عنوان السكانر")
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) {
            s = "http://$s"
        }
        val url = URL(s)
        val portPart = if (url.port > 0) ":${url.port}" else ""
        val path = url.path.trimEnd('/')
        return "${url.protocol}://${url.host}$portPart$path"
    }

    private fun esclRoot(baseUrl: String): String {
        val base = baseUrl.trimEnd('/')
        return if (base.endsWith("/eSCL", true)) base else "$base/eSCL"
    }

    private fun xmlTag(xml: String, tag: String): String? {
        val m = Regex(
            "<(?:[A-Za-z0-9]+:)?$tag>([^<]*)</(?:[A-Za-z0-9]+:)?$tag>"
        ).find(xml)
        return m?.groupValues?.get(1)?.trim()
    }

    private fun xmlAll(xml: String, tag: String): List<String> =
        Regex("<(?:[A-Za-z0-9]+:)?$tag>([^<]*)</(?:[A-Za-z0-9]+:)?$tag>")
            .findAll(xml).map { it.groupValues[1].trim() }.toList()

    /** Fetch + parse ScannerCapabilities into a JSON summary for the UI. */
    fun esclCapabilities(baseUrl: String): JSONObject {
        val root = esclRoot(baseUrl)
        val resp = http("GET", "$root/ScannerCapabilities", timeoutMs = 12000)
        if (resp.status != 200) {
            throw IllegalStateException(
                "السكانر رد بـ ${resp.status} على طلب القدرات — تأكد أن العنوان لسكانر eSCL/AirScan"
            )
        }
        val xml = resp.text()
        val hasPlaten = xml.contains("Platen", true)
        val hasFeeder = xml.contains("Adf", true) || xml.contains("Feeder", true)
        val duplex = Regex("Duplex[^<]*>\\s*true", RegexOption.IGNORE_CASE)
            .containsMatchIn(xml) || xml.contains("AdfDuplexInputCaps", true)
        val resolutions = xmlAll(xml, "XResolution")
            .mapNotNull { it.toIntOrNull() }.distinct().sorted()
        val colorModes = xmlAll(xml, "ColorMode").distinct()
        val formats = (xmlAll(xml, "DocumentFormat") + xmlAll(xml, "DocumentFormatExt"))
            .distinct()
        return JSONObject()
            .put("baseUrl", baseUrl)
            .put("makeModel", xmlTag(xml, "MakeAndModel") ?: "")
            .put("platen", hasPlaten)
            .put("feeder", hasFeeder)
            .put("duplex", duplex)
            .put("resolutions", JSONArray(resolutions.ifEmpty { listOf(200, 300) }))
            .put("colorModes", JSONArray(colorModes.ifEmpty {
                listOf("RGB24", "Grayscale8")
            }))
            .put("formats", JSONArray(formats))
    }

    /**
     * Run one eSCL scan job and download every page.
     * [source] Platen|Feeder, [colorMode] RGB24|Grayscale8|BlackAndWhite1.
     * Returns page image file paths (JPEG; PDF pages rendered if the
     * scanner only offers PDF).
     */
    fun esclScan(
        context: Context,
        baseUrl: String,
        source: String,
        resolution: Int,
        colorMode: String,
        duplex: Boolean
    ): List<String> {
        val root = esclRoot(baseUrl)
        val settings = """<?xml version="1.0" encoding="UTF-8"?>
<pwg:ScanSettings xmlns:pwg="http://www.pwg.org/schemas/2010/12/sm" xmlns:scan="http://schemas.hp.com/imaging/escl/2011/05/03">
  <pwg:Version>2.0</pwg:Version>
  <pwg:ScanRegions><pwg:ScanRegion>
    <pwg:XOffset>0</pwg:XOffset><pwg:YOffset>0</pwg:YOffset>
    <pwg:Width>2550</pwg:Width><pwg:Height>3300</pwg:Height>
    <pwg:ContentRegionUnits>escl:ThreeHundredthsOfInches</pwg:ContentRegionUnits>
  </pwg:ScanRegion></pwg:ScanRegions>
  <pwg:InputSource>${if (source == "Feeder") "Feeder" else "Platen"}</pwg:InputSource>
  <scan:XResolution>$resolution</scan:XResolution>
  <scan:YResolution>$resolution</scan:YResolution>
  <scan:ColorMode>$colorMode</scan:ColorMode>
  <pwg:DocumentFormat>image/jpeg</pwg:DocumentFormat>
  <scan:DocumentFormatExt>image/jpeg</scan:DocumentFormatExt>
  ${if (duplex && source == "Feeder") "<scan:Duplex>true</scan:Duplex>" else ""}
</pwg:ScanSettings>"""
        val create = http(
            "POST", "$root/ScanJobs",
            mapOf("Content-Type" to "text/xml; charset=utf-8"),
            settings.toByteArray(Charsets.UTF_8), 20000
        )
        if (create.status !in intArrayOf(200, 201)) {
            throw IllegalStateException(
                when (create.status) {
                    409 -> "السكانر مشغول أو الغطاء مفتوح أو لا ورق في المغذي (409)"
                    503 -> "السكانر غير جاهز حاليًا (503) — جرّب بعد لحظات"
                    else -> "رفض السكانر بدء المسح: ${create.status}"
                }
            )
        }
        val location = create.header("location")
            ?: throw IllegalStateException("السكانر لم يرجع رابط مهمة المسح")
        val jobUrl = URL(URL("$root/"), location).toString().trimEnd('/')
        val dir = File(context.cacheDir, "escl").apply { mkdirs() }
        val pages = ArrayList<String>()
        try {
            var emptyPolls = 0
            while (pages.size < 100) {
                val resp = http("GET", "$jobUrl/NextDocument", timeoutMs = 60000)
                when (resp.status) {
                    200 -> {
                        emptyPolls = 0
                        val type = resp.header("content-type") ?: ""
                        val isPdf = type.contains("pdf", true) ||
                            (resp.body.size > 4 && String(resp.body, 0, 4, Charsets.US_ASCII) == "%PDF")
                        if (isPdf) {
                            val tmp = File(dir, "escl_${System.currentTimeMillis()}.pdf")
                            tmp.writeBytes(resp.body)
                            val fd = ParcelFileDescriptor.open(
                                tmp, ParcelFileDescriptor.MODE_READ_ONLY
                            )
                            val renderer = PdfRenderer(fd)
                            for (i in 0 until renderer.pageCount) {
                                val page = renderer.openPage(i)
                                val scale = max(1f, 2000f / max(1, page.width))
                                val bmp = Bitmap.createBitmap(
                                    (page.width * scale).toInt().coerceAtLeast(1),
                                    (page.height * scale).toInt().coerceAtLeast(1),
                                    Bitmap.Config.ARGB_8888
                                )
                                bmp.eraseColor(android.graphics.Color.WHITE)
                                page.render(
                                    bmp, null, null,
                                    PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY
                                )
                                page.close()
                                val out = File(
                                    dir, "escl_${System.currentTimeMillis()}_$i.jpg"
                                )
                                out.outputStream().use {
                                    bmp.compress(Bitmap.CompressFormat.JPEG, 92, it)
                                }
                                bmp.recycle()
                                pages.add(out.absolutePath)
                            }
                            renderer.close()
                            fd.close()
                            tmp.delete()
                        } else {
                            val out = File(dir, "escl_${System.currentTimeMillis()}.jpg")
                            out.writeBytes(resp.body)
                            pages.add(out.absolutePath)
                        }
                        if (source != "Feeder") break
                    }
                    404 -> break // no more documents
                    503 -> {
                        // scanner still working on the next page
                        if (++emptyPolls > 40) break
                        Thread.sleep(1200)
                    }
                    else -> {
                        if (pages.isEmpty()) {
                            throw IllegalStateException(
                                "فشل تنزيل الصفحة من السكانر: ${resp.status}"
                            )
                        }
                        break
                    }
                }
            }
        } finally {
            try { http("DELETE", jobUrl, timeoutMs = 8000) } catch (t: Throwable) {}
        }
        if (pages.isEmpty()) {
            throw IllegalStateException("لم تصل أي صفحة من السكانر — تأكد من الورق والغطاء")
        }
        return pages
    }
}
