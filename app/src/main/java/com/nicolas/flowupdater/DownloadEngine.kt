package com.nicolas.flowupdater

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

class WebViewDownloadBridge {
    private val lock = Any()
    private var activeSessionId: String? = null
    private var output: BufferedOutputStream? = null
    private var onProgressCb: ((Long, Long) -> Unit)? = null
    private var onDoneCb: ((Boolean, String) -> Unit)? = null

    @Volatile
    var lastActivityMs: Long = 0L
        private set

    fun startSession(
        destFile: File,
        onProgress: (Long, Long) -> Unit,
        onDone: (Boolean, String) -> Unit
    ): String {
        synchronized(lock) {
            closeStreamLocked()
            val id = UUID.randomUUID().toString()
            destFile.parentFile?.mkdirs()
            if (destFile.exists()) destFile.delete()
            activeSessionId = id
            output = BufferedOutputStream(FileOutputStream(destFile), 32 * 1024)
            onProgressCb = onProgress
            onDoneCb = onDone
            lastActivityMs = System.currentTimeMillis()
            return id
        }
    }

    fun cancelSession(sessionId: String) {
        synchronized(lock) {
            if (activeSessionId == sessionId) {
                closeStreamLocked()
                activeSessionId = null
                onProgressCb = null
                onDoneCb = null
            }
        }
    }

    @JavascriptInterface
    fun onChunk(sessionId: String, base64Data: String, loadedBytes: Long, totalBytes: Long) {
        var progressCb: ((Long, Long) -> Unit)? = null
        var writeErrorCb: ((Boolean, String) -> Unit)? = null
        var writeErrorMsg: String? = null
        synchronized(lock) {
            if (activeSessionId != sessionId) return
            lastActivityMs = System.currentTimeMillis()
            try {
                val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                output?.write(bytes)
                progressCb = onProgressCb
            } catch (e: Exception) {
                writeErrorMsg = "Error escribiendo chunk: ${e.message}"
                writeErrorCb = finishLocked()
                progressCb = null
            }
        }
        if (writeErrorCb != null && writeErrorMsg != null) {
            writeErrorCb?.invoke(false, writeErrorMsg!!)
            return
        }
        progressCb?.invoke(loadedBytes, totalBytes)
    }

    @JavascriptInterface
    fun onComplete(sessionId: String) {
        val cb: ((Boolean, String) -> Unit)?
        synchronized(lock) {
            if (activeSessionId != sessionId) return
            lastActivityMs = System.currentTimeMillis()
            try {
                output?.flush()
            } catch (_: Exception) {
            }
            cb = finishLocked()
        }
        cb?.invoke(true, "OK WebView")
    }

    @JavascriptInterface
    fun onError(sessionId: String, reason: String) {
        val cb: ((Boolean, String) -> Unit)?
        synchronized(lock) {
            if (activeSessionId != sessionId) return
            cb = finishLocked()
        }
        cb?.invoke(false, reason)
    }

    private fun finishLocked(): ((Boolean, String) -> Unit)? {
        closeStreamLocked()
        activeSessionId = null
        onProgressCb = null
        val cb = onDoneCb
        onDoneCb = null
        return cb
    }

    private fun closeStreamLocked() {
        try {
            output?.flush()
        } catch (_: Exception) {
        }
        try {
            output?.close()
        } catch (_: Exception) {
        }
        output = null
    }
}

class DownloadEngine(
    private val context: Context,
    private val client: OkHttpClient,
    private val defaultUserAgent: String
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun updatesDir(): File = File(context.cacheDir, "updates").apply { mkdirs() }

    fun cleanTempUpdates() {
        try {
            File(context.cacheDir, "updates").deleteRecursively()
            File(context.filesDir, "updates").deleteRecursively()
            context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.listFiles()?.forEach {
                if (it.name.startsWith("flow_")) it.delete()
            }
        } catch (_: Exception) {
        }
    }

    suspend fun downloadDirect(
        release: FlowRelease,
        onStatus: (String) -> Unit,
        onProgress: (Int) -> Unit
    ): DownloadAttemptResult {
        val captured = CapturedDownload(
            url = release.targetUrl,
            userAgent = defaultUserAgent,
            cookies = "",
            referer = "",
            expectedSizeBytes = release.expectedSizeBytes
        )
        onStatus("Descargando ${release.versionName} desde ${release.source}...")
        val destOk = File(updatesDir(), "flow_direct_${System.currentTimeMillis()}.pkg")
        val r1 = downloadViaOkHttp(
            captured = captured,
            destFile = destOk,
            expectedSha1 = release.expectedSha1,
            onProgress = onProgress
        )
        if (r1.file != null) return r1

        onStatus("Reintentando descarga con gestor del sistema...")
        val r2 = downloadViaSystemDownloadManager(
            captured = captured,
            expectedSha1 = release.expectedSha1,
            onProgress = onProgress
        )
        if (r2.file != null) return r2

        return DownloadAttemptResult(null, "${r1.diagnostic} | ${r2.diagnostic}")
    }

    suspend fun downloadCapturedResilient(
        captured: CapturedDownload,
        webView: WebView,
        bridge: WebViewDownloadBridge,
        sourceName: String,
        onStatus: (String) -> Unit,
        onProgress: (Int) -> Unit
    ): DownloadAttemptResult {
        val diagnostics = mutableListOf<String>()

        // Capa 1: OkHttp con exactamente el User-Agent, Cookie y Referer del WebView
        onStatus("Descargando paquete desde $sourceName (Motor rápido)...")
        val dest1 = File(updatesDir(), "flow_ok_${System.currentTimeMillis()}.pkg")
        val okRes = downloadViaOkHttp(captured, dest1, expectedSha1 = "", onProgress = onProgress)
        if (okRes.file != null) return okRes
        diagnostics.add("OkHttp: ${okRes.diagnostic}")
        dest1.delete()

        // Capa 2: Descarga directa dentro de WebView (mismo TLS/HTTP2/Cloudflare session)
        onStatus("Superando protección de $sourceName desde navegador interno...")
        val dest2 = File(updatesDir(), "flow_wv_${System.currentTimeMillis()}.pkg")
        val wvRes = downloadViaWebViewBridge(
            webView = webView,
            bridge = bridge,
            captured = captured,
            destFile = dest2,
            allowOriginSwitchOnCors = true,
            onProgress = onProgress
        )
        if (wvRes.file != null) return wvRes
        diagnostics.add("WebView: ${wvRes.diagnostic}")
        dest2.delete()

        // Capa 3: DownloadManager del sistema (sin VISIBILITY_HIDDEN restrictivo y con detección de stall)
        onStatus("Reintentando descarga con motor nativo del sistema...")
        val dmRes = downloadViaSystemDownloadManager(captured, expectedSha1 = "", onProgress = onProgress)
        if (dmRes.file != null) return dmRes
        diagnostics.add("DM: ${dmRes.diagnostic}")

        return DownloadAttemptResult(null, diagnostics.joinToString(" | "))
    }

    suspend fun downloadViaOkHttp(
        captured: CapturedDownload,
        destFile: File,
        expectedSha1: String = "",
        onProgress: (Int) -> Unit
    ): DownloadAttemptResult = withContext(Dispatchers.IO) {
        if (captured.url.startsWith("blob:", ignoreCase = true) ||
            captured.url.startsWith("data:", ignoreCase = true)
        ) {
            return@withContext DownloadAttemptResult(null, "URL ${captured.url.substringBefore(':')} requiere navegador", "OkHttp")
        }

        try {
            val ua = captured.userAgent.ifBlank { defaultUserAgent }
            val reqBuilder = Request.Builder()
                .url(captured.url)
                .header("User-Agent", ua)
                .header("Accept", "application/vnd.android.package-archive,application/octet-stream,*/*;q=0.8")
                .header("Accept-Language", "es-AR,es;q=0.9,en-US;q=0.8,en;q=0.7")
            if (captured.referer.isNotBlank()) reqBuilder.header("Referer", captured.referer)
            if (captured.cookies.isNotBlank()) reqBuilder.header("Cookie", captured.cookies)

            client.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    return@withContext DownloadAttemptResult(null, "HTTP ${response.code}", "OkHttp")
                }
                val body = response.body ?: return@withContext DownloadAttemptResult(null, "Respuesta vacía", "OkHttp")
                val contentType = response.header("Content-Type") ?: "desconocido"
                if (isNonBinaryContentType(contentType)) {
                    return@withContext DownloadAttemptResult(null, "Bloqueo web ($contentType)", "OkHttp")
                }

                val headerLen = body.contentLength()
                val expectedLen = when {
                    headerLen > 0 -> headerLen
                    captured.expectedSizeBytes > 0 -> captured.expectedSizeBytes
                    else -> -1L
                }

                var totalRead = 0L
                var lastPct = -1
                body.byteStream().use { input ->
                    BufferedOutputStream(FileOutputStream(destFile), 32 * 1024).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            coroutineContext.ensureActive()
                            output.write(buffer, 0, bytesRead)
                            totalRead += bytesRead
                            if (expectedLen > 0) {
                                val pct = ((totalRead * 100) / expectedLen).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (expectedLen > 0 && totalRead < expectedLen) {
                    destFile.delete()
                    return@withContext DownloadAttemptResult(
                        null,
                        "Descarga truncada ($totalRead / $expectedLen bytes)",
                        "OkHttp"
                    )
                }

                val validationErr = validateZipPackage(destFile, expectedLen, expectedSha1)
                if (validationErr != null) {
                    destFile.delete()
                    return@withContext DownloadAttemptResult(null, validationErr, "OkHttp")
                }

                onProgress(100)
                DownloadAttemptResult(destFile, "OK (${destFile.length() / 1024} KB)", "OkHttp")
            }
        } catch (ce: CancellationException) {
            destFile.delete()
            throw ce
        } catch (e: Exception) {
            destFile.delete()
            DownloadAttemptResult(null, e.message ?: "Error de red", "OkHttp")
        }
    }

    private suspend fun downloadViaWebViewBridge(
        webView: WebView,
        bridge: WebViewDownloadBridge,
        captured: CapturedDownload,
        destFile: File,
        allowOriginSwitchOnCors: Boolean,
        onProgress: (Int) -> Unit
    ): DownloadAttemptResult {
        val firstAttempt = executeWebViewFetchOnce(webView, bridge, captured, destFile, onProgress)
        if (firstAttempt.file != null) return firstAttempt

        if (allowOriginSwitchOnCors &&
            firstAttempt.diagnostic.contains("CORS_OR_NETWORK", ignoreCase = true) &&
            (captured.url.startsWith("http://") || captured.url.startsWith("https://"))
        ) {
            val origin = extractOriginUrl(captured.url)
            if (origin != null) {
                val loadedOrigin = switchWebViewOrigin(webView, origin)
                if (loadedOrigin) {
                    destFile.delete()
                    return executeWebViewFetchOnce(webView, bridge, captured, destFile, onProgress)
                }
            }
        }
        return firstAttempt
    }

    private suspend fun switchWebViewOrigin(webView: WebView, originUrl: String): Boolean {
        return withTimeoutOrNull(8_000L) {
            suspendCancellableCoroutine { cont ->
                mainHandler.post {
                    webView.webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            if (cont.isActive) cont.resume(true)
                        }
                    }
                    webView.loadDataWithBaseURL(
                        originUrl,
                        "<!doctype html><html><body></body></html>",
                        "text/html",
                        "utf-8",
                        null
                    )
                }
            }
        } ?: false
    }

    private suspend fun executeWebViewFetchOnce(
        webView: WebView,
        bridge: WebViewDownloadBridge,
        captured: CapturedDownload,
        destFile: File,
        onProgress: (Int) -> Unit
    ): DownloadAttemptResult {
        var lastPct = -1
        val resultRef = arrayOfNulls<Pair<Boolean, String>>(1)

        val sessionId = bridge.startSession(
            destFile = destFile,
            onProgress = { loaded, total ->
                val expected = if (total > 0) total else captured.expectedSizeBytes
                if (expected > 0) {
                    val pct = ((loaded * 100) / expected).toInt().coerceIn(0, 100)
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                }
            },
            onDone = { success, msg ->
                resultRef[0] = success to msg
            }
        )

        val quotedUrl = JSONObject.quote(captured.url)
        val quotedSession = JSONObject.quote(sessionId)
        val js = """
            (async function() {
                const sid = $quotedSession;
                const targetUrl = $quotedUrl;
                try {
                    const resp = await fetch(targetUrl, {
                        method: 'GET',
                        credentials: 'include',
                        redirect: 'follow'
                    });
                    if (!resp.ok) {
                        window.FlowDownloader.onError(sid, 'HTTP ' + resp.status);
                        return;
                    }
                    const ct = (resp.headers.get('content-type') || '').toLowerCase();
                    if (ct.includes('text/html') || ct.includes('application/xhtml') || ct.includes('text/plain')) {
                        window.FlowDownloader.onError(sid, 'Bloqueo HTML (' + ct + ')');
                        return;
                    }
                    const total = parseInt(resp.headers.get('content-length') || '0', 10) || 0;
                    if (!resp.body || !resp.body.getReader) {
                        const buf = new Uint8Array(await resp.arrayBuffer());
                        const step = 32768;
                        let off = 0;
                        while (off < buf.length) {
                            const end = Math.min(off + step, buf.length);
                            let bin = '';
                            for (let i = off; i < end; i++) bin += String.fromCharCode(buf[i]);
                            window.FlowDownloader.onChunk(sid, btoa(bin), end, buf.length);
                            off = end;
                        }
                        window.FlowDownloader.onComplete(sid);
                        return;
                    }
                    const reader = resp.body.getReader();
                    let loaded = 0;
                    let pending = new Uint8Array(0);
                    const emitSize = 49152; // múltiplo de 3 para Base64 limpio
                    function flushChunk(bytes) {
                        let bin = '';
                        const slice = 4096;
                        for (let i = 0; i < bytes.length; i += slice) {
                            const sub = bytes.subarray(i, Math.min(i + slice, bytes.length));
                            bin += String.fromCharCode.apply(null, sub);
                        }
                        window.FlowDownloader.onChunk(sid, btoa(bin), loaded, total);
                    }
                    while (true) {
                        const { done, value } = await reader.read();
                        if (done) break;
                        if (value && value.length > 0) {
                            loaded += value.length;
                            const merged = new Uint8Array(pending.length + value.length);
                            merged.set(pending, 0);
                            merged.set(value, pending.length);
                            pending = merged;
                            while (pending.length >= emitSize) {
                                flushChunk(pending.subarray(0, emitSize));
                                pending = pending.subarray(emitSize);
                            }
                        }
                    }
                    if (pending.length > 0) {
                        flushChunk(pending);
                    }
                    window.FlowDownloader.onComplete(sid);
                } catch (err) {
                    const msg = (err && err.message) ? err.message : String(err);
                    const tag = msg.toLowerCase().includes('fetch') ? 'CORS_OR_NETWORK: ' + msg : msg;
                    window.FlowDownloader.onError(sid, tag);
                }
            })();
        """.trimIndent()

        mainHandler.post {
            webView.evaluateJavascript(js, null)
        }

        return try {
            val startWait = System.currentTimeMillis()
            val maxTotalMs = 180_000L
            val maxInactivityMs = 25_000L
            while (resultRef[0] == null) {
                coroutineContext.ensureActive()
                val now = System.currentTimeMillis()
                if (now - bridge.lastActivityMs > maxInactivityMs) {
                    bridge.cancelSession(sessionId)
                    destFile.delete()
                    return DownloadAttemptResult(null, "Timeout sin datos en navegador (25s)", "WebView")
                }
                if (now - startWait > maxTotalMs) {
                    bridge.cancelSession(sessionId)
                    destFile.delete()
                    return DownloadAttemptResult(null, "Timeout total de descarga (180s)", "WebView")
                }
                delay(200)
            }

            val (success, msg) = resultRef[0]!!
            if (!success) {
                destFile.delete()
                return DownloadAttemptResult(null, msg, "WebView")
            }

            val validationErr = withContext(Dispatchers.IO) {
                validateZipPackage(destFile, captured.expectedSizeBytes, "")
            }
            if (validationErr != null) {
                destFile.delete()
                return DownloadAttemptResult(null, validationErr, "WebView")
            }

            onProgress(100)
            DownloadAttemptResult(destFile, "OK (${destFile.length() / 1024} KB)", "WebView")
        } catch (ce: CancellationException) {
            bridge.cancelSession(sessionId)
            destFile.delete()
            throw ce
        }
    }

    suspend fun downloadViaSystemDownloadManager(
        captured: CapturedDownload,
        expectedSha1: String = "",
        onProgress: (Int) -> Unit
    ): DownloadAttemptResult = withContext(Dispatchers.IO) {
        if (!captured.url.startsWith("http://") && !captured.url.startsWith("https://")) {
            return@withContext DownloadAttemptResult(null, "Esquema no soportado por DM", "DM")
        }

        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        val fileName = "flow_dm_${System.currentTimeMillis()}.pkg"
        val extDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: return@withContext DownloadAttemptResult(null, "Sin almacenamiento externo privado", "DM")
        extDir.mkdirs()
        val destFile = File(extDir, fileName)
        if (destFile.exists()) destFile.delete()

        var downloadId = -1L
        return@withContext try {
            val request = DownloadManager.Request(Uri.parse(captured.url)).apply {
                setTitle("Flow Updater")
                setDescription("Descargando paquete de actualización")
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
                addRequestHeader("User-Agent", captured.userAgent.ifBlank { defaultUserAgent })
                if (captured.referer.isNotBlank()) addRequestHeader("Referer", captured.referer)
                if (captured.cookies.isNotBlank()) addRequestHeader("Cookie", captured.cookies)
                setDestinationUri(Uri.fromFile(destFile))
            }

            downloadId = dm.enqueue(request)
            var lastBytes = -1L
            var lastProgressTime = System.currentTimeMillis()
            val startTime = lastProgressTime
            var lastStatusText = "Iniciando"

            var outcome: DownloadAttemptResult? = null
            while (outcome == null) {
                coroutineContext.ensureActive()
                delay(800)

                val query = DownloadManager.Query().setFilterById(downloadId)
                dm.query(query)?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        outcome = DownloadAttemptResult(null, "Descarga removida por el sistema", "DM")
                        return@use
                    }
                    val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                    val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                    val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                    val soFar = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))

                    if (soFar > lastBytes) {
                        lastBytes = soFar
                        lastProgressTime = System.currentTimeMillis()
                    }
                    if (total > 0) {
                        val pct = ((soFar * 100) / total).toInt().coerceIn(0, 100)
                        onProgress(pct)
                    }

                    when (status) {
                        DownloadManager.STATUS_SUCCESSFUL -> {
                            val validationErr = validateZipPackage(destFile, captured.expectedSizeBytes, expectedSha1)
                            outcome = if (validationErr == null) {
                                onProgress(100)
                                DownloadAttemptResult(destFile, "OK DM (${destFile.length() / 1024} KB)", "DM")
                            } else {
                                destFile.delete()
                                DownloadAttemptResult(null, validationErr, "DM")
                            }
                        }
                        DownloadManager.STATUS_FAILED -> {
                            destFile.delete()
                            outcome = DownloadAttemptResult(null, "DM Error (${describeDmReason(reason)})", "DM")
                        }
                        DownloadManager.STATUS_PAUSED -> {
                            lastStatusText = "Pausado (${describeDmReason(reason)})"
                        }
                        DownloadManager.STATUS_PENDING -> {
                            lastStatusText = "Pendiente"
                        }
                        DownloadManager.STATUS_RUNNING -> {
                            lastStatusText = "Descargando"
                        }
                    }
                }

                if (outcome != null) break

                val now = System.currentTimeMillis()
                // Si está pausado o sin progreso por 25s, abortar rápido en vez de colgar 90s
                if (now - lastProgressTime > 25_000L) {
                    dm.remove(downloadId)
                    destFile.delete()
                    outcome = DownloadAttemptResult(null, "DM detenido ($lastStatusText)", "DM")
                } else if (now - startTime > 150_000L) {
                    dm.remove(downloadId)
                    destFile.delete()
                    outcome = DownloadAttemptResult(null, "DM Timeout total", "DM")
                }
            }
            outcome!!
        } catch (ce: CancellationException) {
            if (downloadId >= 0) try { dm.remove(downloadId) } catch (_: Exception) {}
            destFile.delete()
            throw ce
        } catch (e: Exception) {
            if (downloadId >= 0) try { dm.remove(downloadId) } catch (_: Exception) {}
            destFile.delete()
            DownloadAttemptResult(null, "DM Excepción: ${e.message}", "DM")
        }
    }

    companion object {
        fun isNonBinaryContentType(contentType: String): Boolean {
            val lower = contentType.lowercase(Locale.US)
            return lower.contains("text/html") ||
                lower.contains("application/xhtml") ||
                lower.contains("text/plain") ||
                lower.contains("application/json")
        }

        fun hasZipMagicBytes(file: File): Boolean {
            if (!file.exists() || file.length() < 4) return false
            return try {
                FileInputStream(file).use { fis ->
                    val header = ByteArray(4)
                    fis.read(header) == 4 &&
                        header[0] == 0x50.toByte() &&
                        header[1] == 0x4B.toByte() &&
                        header[2] == 0x03.toByte() &&
                        header[3] == 0x04.toByte()
                }
            } catch (_: Exception) {
                false
            }
        }

        fun validateZipPackage(
            file: File,
            expectedSizeBytes: Long = -1L,
            expectedSha1: String = ""
        ): String? {
            if (!file.exists() || file.length() < 22) {
                return "Archivo vacío o demasiado pequeño (${file.length()} bytes)"
            }
            if (expectedSizeBytes > 0 && file.length() != expectedSizeBytes) {
                return "Tamaño inválido (${file.length()} / $expectedSizeBytes bytes)"
            }
            if (!hasZipMagicBytes(file)) {
                val preview = readHeadSnippet(file)
                return if (preview.contains("<html", ignoreCase = true) || preview.contains("<!doctype", ignoreCase = true)) {
                    "Respuesta HTML bloqueada en lugar de APK/XAPK"
                } else {
                    "Archivo no ZIP/APK válido (${file.length() / 1024} KB)"
                }
            }
            try {
                ZipFile(file).use { zip ->
                    if (!zip.entries().hasMoreElements()) {
                        return "Archivo ZIP sin entradas"
                    }
                }
            } catch (e: Exception) {
                return "ZIP/APK corrupto o truncado (${e.message ?: "Central Directory inválido"})"
            }

            if (expectedSha1.isNotBlank()) {
                val actualSha1 = computeSha1(file)
                if (!actualSha1.equals(expectedSha1.trim(), ignoreCase = true)) {
                    return "Checksum SHA-1 no coincide"
                }
            }
            return null
        }

        private fun readHeadSnippet(file: File): String {
            return try {
                FileInputStream(file).use { fis ->
                    val buf = ByteArray(256)
                    val n = fis.read(buf)
                    if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                }
            } catch (_: Exception) {
                ""
            }
        }

        private fun computeSha1(file: File): String {
            val md = MessageDigest.getInstance("SHA-1")
            FileInputStream(file).use { fis ->
                val buf = ByteArray(16 * 1024)
                var read: Int
                while (fis.read(buf).also { read = it } != -1) {
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        private fun extractOriginUrl(url: String): String? {
            return try {
                val uri = Uri.parse(url)
                val scheme = uri.scheme ?: return null
                val host = uri.host ?: return null
                if (uri.port != -1) "$scheme://$host:${uri.port}/" else "$scheme://$host/"
            } catch (_: Exception) {
                null
            }
        }

        private fun describeDmReason(reason: Int): String = when (reason) {
            DownloadManager.ERROR_CANNOT_RESUME -> "No reanudable"
            DownloadManager.ERROR_DEVICE_NOT_FOUND -> "Sin almacenamiento"
            DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "Archivo existente"
            DownloadManager.ERROR_FILE_ERROR -> "Error de archivo"
            DownloadManager.ERROR_HTTP_DATA_ERROR -> "Error HTTP de datos"
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Sin espacio"
            DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Demasiadas redirecciones"
            DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Código HTTP rechazado"
            DownloadManager.PAUSED_QUEUED_FOR_WIFI -> "Esperando Wi-Fi"
            DownloadManager.PAUSED_UNKNOWN -> "Pausa desconocida"
            DownloadManager.PAUSED_WAITING_FOR_NETWORK -> "Sin red"
            DownloadManager.PAUSED_WAITING_TO_RETRY -> "Esperando reintento (posible bloqueo)"
            else -> "Código $reason"
        }
    }
}
