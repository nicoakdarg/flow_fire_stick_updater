package com.nicolas.flowupdater

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume

data class FlowRelease(
    val versionName: String,
    val releaseDate: String,
    val dateSortKey: Long,
    val source: String,
    val targetUrl: String,
    val fallbackUrl: String? = null,
    val isDirectDownload: Boolean = false
)

data class CapturedDownload(
    val url: String,
    val userAgent: String,
    val cookies: String,
    val referer: String
)

class MainActivity : AppCompatActivity() {

    private val knownFlowPackages = listOf(
        "ar.com.flow.androidtv",
        "ar.com.personal.flow.tv",
        "com.cablevision.flow.androidtv",
        "ar.com.cablevision.flow",
        "com.flow.tv",
        "ar.com.flow.tv"
    )

    private lateinit var txtStatus: TextView
    private lateinit var txtInstalled: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var activeWebView: WebView

    private val fireTvUserAgent =
        "Mozilla/5.0 (Linux; Android 11; AFTMM Build/RS8149) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUi()
        checkInstalledFlow()
        if (!handleInstallerIntent(intent)) {
            cleanTempUpdates()
            fetchLatestVersions()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleInstallerIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        checkInstalledFlow()
    }

    private fun handleInstallerIntent(intent: Intent?): Boolean {
        if (intent == null) return false
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -999)
        if (status == -999) return false

        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirmIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirmIntent != null) {
                    confirmIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(confirmIntent)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                cleanTempUpdates()
                txtStatus.text = "¡Flow Android TV instalado y archivos temporales eliminados!"
                checkInstalledFlow()
            }
            else -> {
                cleanTempUpdates()
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Cancelado/Error ($status)"
                txtStatus.text = "Instalación no completada ($msg). Temporales limpiados."
            }
        }
        return true
    }

    private fun cleanTempUpdates() {
        try {
            val updatesDir = File(cacheDir, "updates")
            if (updatesDir.exists()) {
                updatesDir.deleteRecursively()
            }
        } catch (_: Exception) { }
    }

    private fun isValidApkFile(file: File): Boolean {
        if (!file.exists() || file.length() < 1_000_000L) return false
        return try {
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(file.absolutePath, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(file.absolutePath, 0)
            }
            info != null && info.packageName.contains("flow", ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
            setBackgroundColor(0xFF10141D.toInt())
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val title = TextView(this).apply {
            text = "Flow Updater — Fire TV 4K"
            textSize = 24f
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        activeWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(1, 1)
            alpha = 0.01f
            isFocusable = false
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = fireTvUserAgent
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(activeWebView, true)

        headerRow.addView(title)
        headerRow.addView(activeWebView)

        txtInstalled = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF4ADE80.toInt())
            setPadding(0, 8, 0, 16)
        }

        val btnRefresh = Button(this).apply {
            text = "Buscar últimas 10 versiones"
            isFocusable = true
            setOnClickListener { fetchLatestVersions() }
        }

        txtStatus = TextView(this).apply {
            text = "Listo"
            textSize = 14f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 12, 0, 12)
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }

        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)

        root.addView(headerRow)
        root.addView(txtInstalled)
        root.addView(btnRefresh)
        root.addView(txtStatus)
        root.addView(progressBar)
        root.addView(scroll)

        setContentView(root)
    }

    private fun getCandidatePackages(): List<String> {
        val candidates = linkedSetOf<String>()
        candidates.addAll(knownFlowPackages)
        try {
            val installedApps = packageManager.getInstalledApplications(0)
            for (app in installedApps) {
                val pkg = app.packageName.lowercase()
                if (pkg.contains("flow") && (pkg.contains("tv") || pkg.contains("cablevision") || pkg.contains("personal") || pkg.startsWith("ar.com.flow"))) {
                    candidates.add(app.packageName)
                }
            }
        } catch (_: Exception) { }
        return candidates.toList()
    }

    private fun getInstalledFlowPackage(): Pair<String, String>? {
        for (pkg in getCandidatePackages()) {
            try {
                val info = packageManager.getPackageInfo(pkg, 0)
                return Pair(pkg, info.versionName ?: "Desconocida")
            } catch (_: PackageManager.NameNotFoundException) { }
        }
        return null
    }

    private fun checkInstalledFlow() {
        val installed = getInstalledFlowPackage()
        txtInstalled.text = if (installed != null) {
            "Instalado actualmente: ${installed.first} (v${installed.second})"
        } else {
            "Flow Android TV no está instalado en este Fire Stick"
        }
    }

    private fun extractNumericVersion(text: String): String {
        val match = Regex("""\d+(?:\.\d+)+""").find(text)
        return match?.value ?: ""
    }

    private fun versionSortKey(versionStr: String): Long {
        val parts = extractNumericVersion(versionStr).split(".").mapNotNull { it.toLongOrNull() }
        var score = 0L
        for (i in 0 until 4) {
            val part = parts.getOrElse(i) { 0L }
            score = score * 10000L + part
        }
        return score
    }

    private fun parseReleaseDate(rawDate: String): Pair<String, Long> {
        val clean = rawDate.trim()
        if (clean.isEmpty()) return Pair("Fecha s/d", 0L)

        // 1. Formato ISO: YYYY-MM-DD (ej. 2026-11-28 o 2026-11-28T14:30:00Z)
        Regex("""(\d{4})-(\d{1,2})-(\d{1,2})""").find(clean)?.let { m ->
            val y = m.groupValues[1].toLong()
            val mo = m.groupValues[2].toLong()
            val d = m.groupValues[3].toLong()
            val label = String.format(Locale.US, "%04d-%02d-%02d", y, mo, d)
            return Pair(label, y * 10000L + mo * 100L + d)
        }

        val monthMap = mapOf(
            "jan" to 1L, "ene" to 1L, "january" to 1L, "enero" to 1L,
            "feb" to 2L, "february" to 2L, "febrero" to 2L,
            "mar" to 3L, "march" to 3L, "marzo" to 3L,
            "apr" to 4L, "abr" to 4L, "april" to 4L, "abril" to 4L,
            "may" to 5L, "mayo" to 5L,
            "jun" to 6L, "june" to 6L, "junio" to 6L,
            "jul" to 7L, "july" to 7L, "julio" to 7L,
            "aug" to 8L, "ago" to 8L, "august" to 8L, "agosto" to 8L,
            "sep" to 9L, "sept" to 9L, "september" to 9L, "septiembre" to 9L,
            "oct" to 10L, "october" to 10L, "octubre" to 10L,
            "nov" to 11L, "november" to 11L, "noviembre" to 11L,
            "dec" to 12L, "dic" to 12L, "december" to 12L, "diciembre" to 12L
        )

        // 2. Formato texto inglés/español: "Nov 28, 2026" o "November 28, 2026"
        Regex("""([A-Za-zñÑ]{3,10})\.?\s+(\d{1,2}),?\s+(\d{4})""").find(clean)?.let { m ->
            val mo = monthMap[m.groupValues[1].lowercase(Locale.US)]
            val d = m.groupValues[2].toLongOrNull()
            val y = m.groupValues[3].toLongOrNull()
            if (mo != null && d != null && y != null) {
                val label = String.format(Locale.US, "%04d-%02d-%02d", y, mo, d)
                return Pair(label, y * 10000L + mo * 100L + d)
            }
        }

        // 3. Formato "28 nov 2026" o "28 de nov de 2026"
        Regex("""(\d{1,2})\s+(?:de\s+)?([A-Za-zñÑ]{3,10})\.?\s+(?:de\s+)?(\d{4})""").find(clean)?.let { m ->
            val d = m.groupValues[1].toLongOrNull()
            val mo = monthMap[m.groupValues[2].lowercase(Locale.US)]
            val y = m.groupValues[3].toLongOrNull()
            if (mo != null && d != null && y != null) {
                val label = String.format(Locale.US, "%04d-%02d-%02d", y, mo, d)
                return Pair(label, y * 10000L + mo * 100L + d)
            }
        }

        // 4. Formato numérico DD/MM/YYYY
        Regex("""(\d{1,2})/(\d{1,2})/(\d{4})""").find(clean)?.let { m ->
            val d = m.groupValues[1].toLong()
            val mo = m.groupValues[2].toLong()
            val y = m.groupValues[3].toLong()
            val label = String.format(Locale.US, "%04d-%02d-%02d", y, mo, d)
            return Pair(label, y * 10000L + mo * 100L + d)
        }

        return Pair("Fecha s/d", 0L)
    }

    private suspend fun loadHtmlViaWebView(targetUrl: String): String =
        suspendCancellableCoroutine { cont ->
            activeWebView.setDownloadListener(null)
            activeWebView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    lifecycleScope.launch {
                        delay(4500)
                        activeWebView.evaluateJavascript("document.documentElement.outerHTML") { rawHtml ->
                            if (cont.isActive) {
                                val unescaped = try {
                                    JSONTokener(rawHtml).nextValue().toString()
                                } catch (_: Exception) {
                                    ""
                                }
                                cont.resume(unescaped)
                            }
                        }
                    }
                }
            }
            activeWebView.loadUrl(targetUrl)
        }

    private fun fetchLatestVersions() {
        lifecycleScope.launch {
            txtStatus.text = "Buscando últimas 10 versiones en múltiples fuentes..."
            listContainer.removeAllViews()
            progressBar.progress = 0

            val results = mutableListOf<FlowRelease>()
            val debugNotes = mutableListOf<String>()
            val candidates = getCandidatePackages()

            // 1. Catálogo abierto
            val repoReleases = withContext(Dispatchers.IO) {
                fetchFromOpenCatalog(candidates, debugNotes)
            }
            results.addAll(repoReleases)

            // 2. APKPure (hasta 6 versiones para nutrir el Top 10)
            txtStatus.text = "Consultando APKPure..."
            val apkPureUrls = listOf(
                "https://apkpure.com/es/flow-android-tv/ar.com.flow.androidtv/versions",
                "https://apkpure.com/flow-android-tv/ar.com.flow.androidtv/versions"
            )
            var apkPureCount = 0
            for (url in apkPureUrls) {
                if (apkPureCount >= 6) break
                val html = loadHtmlViaWebView(url)
                if (html.isNotEmpty()) {
                    val doc = Jsoup.parse(html, "https://apkpure.com")
                    val items = doc.select("ul.ver-wrap li, a.ver_download_link, a[data-dt-version]")
                    for (el in items) {
                        val linkEl = if (el.tagName() == "a") el else el.selectFirst("a") ?: continue
                        val rawVer = linkEl.attr("data-dt-version").ifEmpty {
                            el.select(".ver-item-n").text().ifEmpty { linkEl.text().trim() }
                        }
                        val cleanVer = extractNumericVersion(rawVer)
                        val href = linkEl.absUrl("href")

                        val rawDate = el.select(".ver-item-t, .update-on, span.date").text()
                            .ifEmpty { el.text() }
                        val (dateLabel, dateKey) = parseReleaseDate(rawDate)

                        if (cleanVer.isNotEmpty() && href.isNotEmpty() && results.none { it.source == "APKPure" && extractNumericVersion(it.versionName) == cleanVer }) {
                            results.add(
                                FlowRelease(
                                    versionName = "v$cleanVer",
                                    releaseDate = dateLabel,
                                    dateSortKey = dateKey,
                                    source = "APKPure",
                                    targetUrl = href,
                                    isDirectDownload = false
                                )
                            )
                            apkPureCount++
                        }
                        if (apkPureCount >= 6) break
                    }
                }
            }

            // 3. APKMirror (hasta 6 versiones con fecha UTC exacta)
            txtStatus.text = "Consultando APKMirror..."
            val apkMirrorUrls = listOf(
                "https://www.apkmirror.com/apk/cablevision-fibertel/flow-android-tv-android-tv/",
                "https://www.apkmirror.com/apk/cablevision-fibertel/flow-android-tv/",
                "https://www.apkmirror.com/apk/telecom-argentina-s-a/flow-android-tv/"
            )
            var apkMirrorCount = 0
            for (u in apkMirrorUrls) {
                if (apkMirrorCount >= 6) break
                val html = loadHtmlViaWebView(u)
                if (html.isNotEmpty()) {
                    val doc = Jsoup.parse(html, "https://www.apkmirror.com")
                    val rows = doc.select("div.appRow")
                    for (row in rows) {
                        val linkEl = row.selectFirst("a.fontBlack, h5.appRowTitle a") ?: continue
                        val title = linkEl.text().trim()
                        val cleanVer = extractNumericVersion(title)
                        val href = linkEl.absUrl("href")

                        val dateEl = row.selectFirst("span.dateyear_utc")
                        val rawDate = dateEl?.attr("data-utcdate")?.ifEmpty { dateEl.text() }
                            ?: row.text()
                        val (dateLabel, dateKey) = parseReleaseDate(rawDate)

                        if (cleanVer.isNotEmpty() && href.contains("flow") && results.none { it.source == "APKMirror" && extractNumericVersion(it.versionName) == cleanVer }) {
                            results.add(
                                FlowRelease(
                                    versionName = "v$cleanVer",
                                    releaseDate = dateLabel,
                                    dateSortKey = dateKey,
                                    source = "APKMirror",
                                    targetUrl = href,
                                    isDirectDownload = false
                                )
                            )
                            apkMirrorCount++
                        }
                        if (apkMirrorCount >= 6) break
                    }
                }
            }

            if (results.isEmpty()) {
                txtStatus.text = "Sin resultados (${debugNotes.joinToString(" | ")})."
                return@launch
            }

            // Ordenar por fecha de liberación descendente (más actual primero) y desempatar por número de versión
            val sortedReleases = results
                .sortedWith(
                    compareByDescending<FlowRelease> { it.dateSortKey }
                        .thenByDescending { versionSortKey(it.versionName) }
                )
                .take(10)

            txtStatus.text = "Últimas ${sortedReleases.size} versiones (más reciente primero):"
            sortedReleases.forEachIndexed { index, release ->
                val itemBtn = Button(this@MainActivity).apply {
                    text = "${index + 1}. Flow Android TV ${release.versionName}  •  ${release.releaseDate}  [${release.source}]"
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 8, 0, 8) }

                    setOnClickListener { startUpdateFlow(release) }
                }
                listContainer.addView(itemBtn)
                if (index == 0) itemBtn.requestFocus()
            }
        }
    }

        private fun fetchFromOpenCatalog(candidates: List<String>, debugNotes: MutableList<String>): List<FlowRelease> {
        val list = mutableListOf<FlowRelease>()
        for (pkg in candidates) {
            try {
                val apiUrl = "https://ws75.aptoide.com/api/7/app/getMeta?package_name=$pkg"
                val req = Request.Builder().url(apiUrl).header("User-Agent", fireTvUserAgent).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val json = JSONObject(resp.body?.string() ?: return@use)
                    val data = json.optJSONObject("data") ?: return@use
                    val appId = data.optLong("id", -1L)

                    val latestFile = data.optJSONObject("file")
                    if (latestFile != null) {
                        val verName = extractNumericVersion(latestFile.optString("vername"))
                        val apkPath = latestFile.optString("path")
                        val rawDate = data.optString("updated").ifEmpty { data.optString("added") }
                        val (dateLabel, dateKey) = parseReleaseDate(rawDate)
                        if (verName.isNotEmpty() && apkPath.isNotEmpty() && list.none { it.versionName == "v$verName" }) {
                            list.add(FlowRelease("v$verName", dateLabel, dateKey, "Catálogo TV", apkPath, null, isDirectDownload = true))
                        }
                    }

                    if (appId > 0 && list.size < 10) {
                        val histUrl = "https://ws75.aptoide.com/api/7/app/getVersions?app_id=$appId&limit=10"
                        val histReq = Request.Builder().url(histUrl).header("User-Agent", fireTvUserAgent).build()
                        client.newCall(histReq).execute().use { hResp ->
                            val hJson = JSONObject(hResp.body?.string() ?: return@use)
                            val nodes = hJson.optJSONObject("datalist")?.optJSONArray("list")
                            if (nodes != null) {
                                for (i in 0 until nodes.length()) {
                                    val node = nodes.getJSONObject(i)
                                    val f = node.optJSONObject("file") ?: continue
                                    val vName = extractNumericVersion(f.optString("vername"))
                                    val vPath = f.optString("path")
                                    val rawDate = node.optString("updated").ifEmpty { node.optString("added") }
                                    val (dateLabel, dateKey) = parseReleaseDate(rawDate)
                                    if (vName.isNotEmpty() && vPath.isNotEmpty() && list.none { it.versionName == "v$vName" }) {
                                        list.add(FlowRelease("v$vName", dateLabel, dateKey, "Catálogo TV", vPath, null, isDirectDownload = true))
                                    }
                                    if (list.size >= 10) break
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
            if (list.size >= 10) return list
        }
        return list
    }

    private fun startUpdateFlow(release: FlowRelease) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            txtStatus.text = "Activa 'Instalar aplicaciones desconocidas' para Flow Updater y vuelve atrás."
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            return
        }

        lifecycleScope.launch {
            progressBar.progress = 0
            cleanTempUpdates()
            val downloadedFile: File?

            if (release.isDirectDownload) {
                txtStatus.text = "Descargando ${release.versionName}..."
                downloadedFile = withContext(Dispatchers.IO) {
                    downloadDirectFile(release.targetUrl, "https://apkpure.com/", "")
                }
            } else {
                txtStatus.text = "Navegando página oficial de descarga (${release.source})..."
                val captured = withTimeoutOrNull(35_000L) {
                    captureDownloadViaBrowser(release.targetUrl)
                }
                if (captured == null) {
                    cleanTempUpdates()
                    txtStatus.text = "No se pudo interceptar el enlace de descarga en ${release.source}. Temporales limpiados."
                    return@launch
                }
                txtStatus.text = "Descargando binario desde ${release.source}..."
                downloadedFile = withContext(Dispatchers.IO) {
                    downloadDirectFile(captured.url, captured.referer, captured.cookies)
                }
            }

            if (downloadedFile == null) {
                cleanTempUpdates()
                txtStatus.text = "El servidor (${release.source}) bloqueó o corrompió la descarga. Temporales limpiados."
                return@launch
            }

            val installed = getInstalledFlowPackage()
            if (installed != null) {
                txtStatus.text = "Confirma la desinstalación de la versión actual..."
                val uninstallIntent = Intent(Intent.ACTION_DELETE).apply {
                    data = Uri.parse("package:${installed.first}")
                }
                startActivity(uninstallIntent)
                delay(2500)
            }

            txtStatus.text = "Abriendo instalador para ${release.versionName}..."
            installPackageFile(downloadedFile)
        }
    }

    private suspend fun captureDownloadViaBrowser(startUrl: String): CapturedDownload? =
        suspendCancellableCoroutine { cont ->
            var lastPageUrl = startUrl

            activeWebView.setDownloadListener { downloadUrl, userAgent, _, _, _ ->
                if (cont.isActive) {
                    val cookies = CookieManager.getInstance().getCookie(downloadUrl)
                        ?: CookieManager.getInstance().getCookie(lastPageUrl)
                        ?: ""
                    cont.resume(CapturedDownload(downloadUrl, userAgent, cookies, lastPageUrl))
                }
            }

            activeWebView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return false
                    if (u.startsWith("http://") || u.startsWith("https://")) {
                        lastPageUrl = u
                        return false
                    }
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (url != null) lastPageUrl = url
                    lifecycleScope.launch {
                        delay(3500)
                        if (!cont.isActive) return@launch
                        val autoClickJs = """
                            (function() {
                                var variantLink = document.querySelector("div.variants-table a.accent_color, a[href*='-android-apk-download/']");
                                if (variantLink && !document.querySelector("a.downloadButton")) {
                                    variantLink.click();
                                    return "clicked_variant";
                                }
                                var dlBtn = document.querySelector("a#download_link, a.download-start-btn, a.downloadButton, a[href*='download.php?id=']");
                                if (dlBtn) {
                                    dlBtn.click();
                                    return "clicked_download";
                                }
                                var hereLink = document.querySelector("a[data-google-vignette='false'][href*='download'], p a[href*='download.php']");
                                if (hereLink) {
                                    hereLink.click();
                                    return "clicked_here";
                                }
                                return "waiting";
                            })();
                        """.trimIndent()
                        activeWebView.evaluateJavascript(autoClickJs, null)
                    }
                }
            }

            activeWebView.loadUrl(startUrl)
        }

    private fun downloadDirectFile(directUrl: String, referer: String, cookies: String): File? {
        cleanTempUpdates()
        val dir = File(cacheDir, "updates").apply { mkdirs() }
        val tempFile = File(dir, "flow_download.tmp")
        try {
            val reqBuilder = Request.Builder()
                .url(directUrl)
                .header("User-Agent", fireTvUserAgent)
                .header("Accept", "*/*")
            if (referer.isNotEmpty()) reqBuilder.header("Referer", referer)
            if (cookies.isNotEmpty()) reqBuilder.header("Cookie", cookies)

            val response = client.newCall(reqBuilder.build()).execute()
            if (!response.isSuccessful) {
                cleanTempUpdates()
                return null
            }

            val body = response.body ?: run {
                cleanTempUpdates()
                return null
            }
            val contentType = response.header("Content-Type") ?: ""
            if (contentType.contains("text/html", ignoreCase = true)) {
                cleanTempUpdates()
                return null
            }

            val contentLength = body.contentLength()
            body.byteStream().use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    var totalRead = 0L
                    while (input.read(buffer).also { bytesRead = it } != -1) {
                        output.write(buffer, 0, bytesRead)
                        totalRead += bytesRead
                        if (contentLength > 0) {
                            val pct = ((totalRead * 100) / contentLength).toInt()
                            runOnUiThread { progressBar.progress = pct }
                        }
                    }
                }
            }

            if (isValidApkFile(tempFile)) {
                val apkFile = File(dir, "flow_update.apk")
                if (apkFile.exists()) apkFile.delete()
                tempFile.renameTo(apkFile)
                return apkFile
            }

            var hasInnerApks = false
            try {
                ZipInputStream(tempFile.inputStream()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                            hasInnerApks = true
                            break
                        }
                        entry = zis.nextEntry
                    }
                }
            } catch (_: Exception) { }

            if (hasInnerApks) {
                val xapkFile = File(dir, "flow_update.xapk")
                if (xapkFile.exists()) xapkFile.delete()
                tempFile.renameTo(xapkFile)
                return xapkFile
            }

            cleanTempUpdates()
            return null
        } catch (e: Exception) {
            e.printStackTrace()
            cleanTempUpdates()
            return null
        }
    }

    private fun installPackageFile(file: File) {
        if (file.name.endsWith(".xapk") || file.name.endsWith(".apkm")) {
            installSplitBundle(file)
        } else {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }
    }

    private fun installSplitBundle(bundleFile: File) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                withContext(Dispatchers.Main) {
                    txtStatus.text = "Extrayendo y verificando paquetes del bundle..."
                }
                val extractDir = File(cacheDir, "updates/extracted").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val apkFiles = mutableListOf<File>()

                ZipInputStream(bundleFile.inputStream()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                            val outApk = File(extractDir, File(entry.name).name)
                            FileOutputStream(outApk).use { zis.copyTo(it) }
                            if (isValidApkFile(outApk)) {
                                apkFiles.add(outApk)
                            } else {
                                outApk.delete()
                            }
                        }
                        entry = zis.nextEntry
                    }
                }

                if (apkFiles.isEmpty()) {
                    cleanTempUpdates()
                    withContext(Dispatchers.Main) {
                        txtStatus.text = "El servidor devolvió un archivo falso/corrupto (sin APK válido). Temporales limpiados."
                    }
                    return@launch
                }

                val installer = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                val sessionId = installer.createSession(params)
                val session = installer.openSession(sessionId)

                for (apk in apkFiles) {
                    apk.inputStream().use { input ->
                        session.openWrite(apk.name, 0, apk.length()).use { output ->
                            input.copyTo(output)
                            session.fsync(output)
                        }
                    }
                }

                cleanTempUpdates()

                val callbackIntent = Intent(this@MainActivity, MainActivity::class.java).apply {
                    action = "com.nicolas.flowupdater.INSTALL_COMPLETE"
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                val pendingIntent = PendingIntent.getActivity(
                    this@MainActivity,
                    sessionId,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pendingIntent.intentSender)
            } catch (e: Exception) {
                cleanTempUpdates()
                withContext(Dispatchers.Main) {
                    txtStatus.text = "Error instalando bundle: ${e.message}"
                }
            }
        }
    }
}
