package com.nicolas.flowupdater

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.view.View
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
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.io.File
import java.io.FileInputStream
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
    val isDirectDownload: Boolean = false
)

data class CapturedDownload(
    val url: String,
    val userAgent: String,
    val cookies: String,
    val referer: String
)

data class ParsedApkUnit(
    val file: File,
    val packageName: String,
    val isBaseApk: Boolean,
    val minSdk: Int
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
    private lateinit var listScroll: ScrollView
    private lateinit var listContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var browserPanel: LinearLayout
    private lateinit var activeWebView: WebView
    private lateinit var btnCloseBrowser: Button

    private var pendingFallbackBaseApk: File? = null
    private var pendingAllApks: List<File> = emptyList()
    private var currentInstallStage: Int = 0
    private var activeBrowserCancelCallback: (() -> Unit)? = null

    private val fireTvUserAgent =
        "Mozilla/5.0 (Linux; Android 11; AFTMM Build/RS8149) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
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

    override fun onBackPressed() {
        if (browserPanel.visibility == View.VISIBLE) {
            if (activeWebView.canGoBack()) {
                activeWebView.goBack()
            } else {
                closeInteractiveBrowser()
            }
            return
        }
        super.onBackPressed()
    }

    private fun closeInteractiveBrowser() {
        activeWebView.stopLoading()
        browserPanel.visibility = View.GONE
        listScroll.visibility = View.VISIBLE
        activeBrowserCancelCallback?.invoke()
        activeBrowserCancelCallback = null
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
                pendingFallbackBaseApk = null
                pendingAllApks = emptyList()
                currentInstallStage = 0
                cleanTempUpdates()
                txtStatus.text = "¡Flow Android TV instalado correctamente y temporales eliminados!"
                checkInstalledFlow()
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Código $status"
                if (msg.contains("INCOMPATIBLE", ignoreCase = true) || msg.contains("DOWNGRADE", ignoreCase = true)) {
                    val installed = getInstalledFlowPackage()
                    if (installed != null) {
                        txtStatus.text = "Conflicto de firma/versión. Desinstala la anterior y vuelve a tocar la versión."
                        startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${installed.first}")))
                        return true
                    }
                }

                val baseApk = pendingFallbackBaseApk
                if (currentInstallStage == 1 && pendingAllApks.size > 1 && baseApk != null && baseApk.exists()) {
                    txtStatus.text = "Reintentando instalación solo con APK Base (Motor 2/3)..."
                    currentInstallStage = 2
                    launchSessionInstall(listOf(baseApk))
                } else if (currentInstallStage in 1..2 && baseApk != null && baseApk.exists()) {
                    txtStatus.text = "Reintentando con instalador clásico del sistema (Motor 3/3)..."
                    currentInstallStage = 3
                    launchClassicIntentInstall(baseApk)
                } else {
                    cleanTempUpdates()
                    txtStatus.text = "Instalación rechazada tras 3 métodos: $msg (código $status)"
                }
            }
        }
        return true
    }

    private fun cleanTempUpdates() {
        try {
            File(cacheDir, "updates").deleteRecursively()
            getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)?.listFiles()?.forEach {
                if (it.name.startsWith("flow_")) it.delete()
            }
        } catch (_: Exception) { }
    }

    private fun hasZipMagicBytes(file: File): Boolean {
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

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 24, 40, 24)
            setBackgroundColor(0xFF10141D.toInt())
        }

        val title = TextView(this).apply {
            text = "Flow Updater — Fire TV 4K"
            textSize = 22f
            setTextColor(0xFFFFFFFF.toInt())
        }

        txtInstalled = TextView(this).apply {
            textSize = 15f
            setTextColor(0xFF4ADE80.toInt())
            setPadding(0, 6, 0, 12)
        }

        val btnRefresh = Button(this).apply {
            text = "Buscar últimas 10 versiones"
            isFocusable = true
            setOnClickListener {
                if (browserPanel.visibility == View.VISIBLE) closeInteractiveBrowser()
                fetchLatestVersions()
            }
        }

        txtStatus = TextView(this).apply {
            text = "Listo"
            textSize = 14f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, 10, 0, 10)
        }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }

        // Panel interactivo visible para Cloudflare / APKPure / APKMirror
        browserPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        btnCloseBrowser = Button(this).apply {
            text = "Cancelar navegación y volver a la lista"
            isFocusable = true
            setOnClickListener { closeInteractiveBrowser() }
        }

        activeWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            isFocusable = true
            isFocusableInTouchMode = true
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.userAgentString = fireTvUserAgent
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(activeWebView, true)

        browserPanel.addView(btnCloseBrowser)
        browserPanel.addView(activeWebView)

        listScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        listScroll.addView(listContainer)

        root.addView(title)
        root.addView(txtInstalled)
        root.addView(btnRefresh)
        root.addView(txtStatus)
        root.addView(progressBar)
        root.addView(browserPanel)
        root.addView(listScroll)

        setContentView(root)
    }

    private fun getCandidatePackages(): List<String> {
        val candidates = linkedSetOf<String>()
        candidates.addAll(knownFlowPackages)
        try {
            for (app in packageManager.getInstalledApplications(0)) {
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

    private fun extractNumericVersion(text: String): String =
        Regex("""\d+(?:\.\d+)+""").find(text)?.value ?: ""

    private fun versionSortKey(versionStr: String): Long {
        val parts = extractNumericVersion(versionStr).split(".").mapNotNull { it.toLongOrNull() }
        var score = 0L
        for (i in 0 until 4) {
            score = score * 10000L + parts.getOrElse(i) { 0L }
        }
        return score
    }

    private fun parseReleaseDate(rawDate: String): Pair<String, Long> {
        val clean = rawDate.trim()
        if (clean.isEmpty()) return Pair("Fecha s/d", 0L)

        Regex("""(\d{4})-(\d{1,2})-(\d{1,2})""").find(clean)?.let { m ->
            val y = m.groupValues[1].toLong()
            val mo = m.groupValues[2].toLong()
            val d = m.groupValues[3].toLong()
            return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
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

        Regex("""([A-Za-zñÑ]{3,10})\.?\s+(\d{1,2}),?\s+(\d{4})""").find(clean)?.let { m ->
            val mo = monthMap[m.groupValues[1].lowercase(Locale.US)]
            val d = m.groupValues[2].toLongOrNull()
            val y = m.groupValues[3].toLongOrNull()
            if (mo != null && d != null && y != null) {
                return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
            }
        }

        Regex("""(\d{1,2})\s+(?:de\s+)?([A-Za-zñÑ]{3,10})\.?\s+(?:de\s+)?(\d{4})""").find(clean)?.let { m ->
            val d = m.groupValues[1].toLongOrNull()
            val mo = monthMap[m.groupValues[2].lowercase(Locale.US)]
            val y = m.groupValues[3].toLongOrNull()
            if (mo != null && d != null && y != null) {
                return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
            }
        }

        Regex("""(\d{1,2})/(\d{1,2})/(\d{4})""").find(clean)?.let { m ->
            val d = m.groupValues[1].toLong()
            val mo = m.groupValues[2].toLong()
            val y = m.groupValues[3].toLong()
            return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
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
            val candidates = getCandidatePackages()

            results.addAll(withContext(Dispatchers.IO) { fetchFromOpenCatalog(candidates) })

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
                        val rawDate = el.select(".ver-item-t, .update-on, span.date").text().ifEmpty { el.text() }
                        val (dateLabel, dateKey) = parseReleaseDate(rawDate)

                        if (cleanVer.isNotEmpty() && href.isNotEmpty() && results.none { it.source == "APKPure" && extractNumericVersion(it.versionName) == cleanVer }) {
                            results.add(FlowRelease("v$cleanVer", dateLabel, dateKey, "APKPure", href, isDirectDownload = false))
                            apkPureCount++
                        }
                        if (apkPureCount >= 6) break
                    }
                }
            }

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
                        val cleanVer = extractNumericVersion(linkEl.text().trim())
                        val href = linkEl.absUrl("href")
                        val dateEl = row.selectFirst("span.dateyear_utc")
                        val rawDate = dateEl?.attr("data-utcdate")?.ifEmpty { dateEl.text() } ?: row.text()
                        val (dateLabel, dateKey) = parseReleaseDate(rawDate)

                        if (cleanVer.isNotEmpty() && href.contains("flow") && results.none { it.source == "APKMirror" && extractNumericVersion(it.versionName) == cleanVer }) {
                            results.add(FlowRelease("v$cleanVer", dateLabel, dateKey, "APKMirror", href, isDirectDownload = false))
                            apkMirrorCount++
                        }
                        if (apkMirrorCount >= 6) break
                    }
                }
            }

            if (results.isEmpty()) {
                txtStatus.text = "No se encontraron versiones disponibles en este momento."
                return@launch
            }

            val sortedReleases = results
                .sortedWith(
                    compareByDescending<FlowRelease> { it.dateSortKey }
                        .thenByDescending { versionSortKey(it.versionName) }
                )
                .take(10)

            txtStatus.text = "Últimas ${sortedReleases.size} versiones (Catálogo TV = descarga directa en 1 clic):"
            sortedReleases.forEachIndexed { index, release ->
                val modoTag = if (release.isDirectDownload) "Directo 1-Clic" else "Navegador"
                val itemBtn = Button(this@MainActivity).apply {
                    text = "${index + 1}. Flow TV ${release.versionName}  •  ${release.releaseDate}  [${release.source} • $modoTag]"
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
    private fun fetchFromOpenCatalog(candidates: List<String>): List<FlowRelease> {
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
                            list.add(FlowRelease("v$verName", dateLabel, dateKey, "Catálogo TV", apkPath, isDirectDownload = true))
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
                                        list.add(FlowRelease("v$vName", dateLabel, dateKey, "Catálogo TV", vPath, isDirectDownload = true))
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
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }

        lifecycleScope.launch {
            progressBar.progress = 0
            cleanTempUpdates()
            var lastDiagnostic = ""

            val downloadedFile: File? = if (release.isDirectDownload) {
                txtStatus.text = "Descargando ${release.versionName} directo desde Catálogo TV..."
                withContext(Dispatchers.IO) {
                    val (f, err) = downloadViaOkHttp(release.targetUrl, "", "")
                    lastDiagnostic = err
                    if (f != null && hasZipMagicBytes(f)) f else null
                }
            } else {
                txtStatus.text = "Toca el botón de descarga en la página de ${release.source} (la captura es automática)..."
                val captured1 = captureDownloadInteractively(release.targetUrl)

                var resolved: File? = null
                if (captured1 != null) {
                    txtStatus.text = "Descargando binario capturado desde ${release.source}..."
                    resolved = withContext(Dispatchers.IO) {
                        val (f, err) = downloadViaOkHttp(captured1.url, captured1.referer, captured1.cookies)
                        lastDiagnostic = err
                        if (f != null && hasZipMagicBytes(f)) f else {
                            if (f != null) lastDiagnostic = "Archivo no ZIP válido (${f.length() / 1024} KB)"
                            null
                        }
                    }

                    if (resolved == null) {
                        txtStatus.text = "Reintentando descarga con motor nativo del sistema..."
                        resolved = withContext(Dispatchers.IO) {
                            val (dmFile, dmErr) = downloadViaSystemDownloadManager(captured1)
                            lastDiagnostic = dmErr
                            if (dmFile != null && hasZipMagicBytes(dmFile)) dmFile else null
                        }
                    }
                } else {
                    lastDiagnostic = "Navegación cancelada por el usuario"
                }
                resolved
            }

            if (downloadedFile == null) {
                cleanTempUpdates()
                txtStatus.text = "Fallo en ${release.source}: $lastDiagnostic."
                return@launch
            }

            installUniversalPackage(downloadedFile, release.versionName)
        }
    }

    private suspend fun captureDownloadInteractively(startUrl: String): CapturedDownload? =
        suspendCancellableCoroutine { cont ->
            var lastPageUrl = startUrl

            listScroll.visibility = View.GONE
            browserPanel.visibility = View.VISIBLE
            activeWebView.requestFocus()

            activeBrowserCancelCallback = {
                if (cont.isActive) cont.resume(null)
            }

            activeWebView.setDownloadListener { downloadUrl, userAgent, _, _, _ ->
                if (cont.isActive) {
                    val cookies = CookieManager.getInstance().getCookie(downloadUrl)
                        ?: CookieManager.getInstance().getCookie(lastPageUrl)
                        ?: ""
                    browserPanel.visibility = View.GONE
                    listScroll.visibility = View.VISIBLE
                    activeBrowserCancelCallback = null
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
            }

            activeWebView.loadUrl(startUrl)
        }

    private fun downloadViaOkHttp(directUrl: String, referer: String, cookies: String): Pair<File?, String> {
        val dir = File(cacheDir, "updates").apply { mkdirs() }
        val tempFile = File(dir, "flow_download.pkg")
        if (tempFile.exists()) tempFile.delete()
        return try {
            val reqBuilder = Request.Builder()
                .url(directUrl)
                .header("User-Agent", fireTvUserAgent)
                .header("Accept", "*/*")
            if (referer.isNotEmpty()) reqBuilder.header("Referer", referer)
            if (cookies.isNotEmpty()) reqBuilder.header("Cookie", cookies)

            client.newCall(reqBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) return Pair(null, "HTTP ${response.code}")
                val body = response.body ?: return Pair(null, "Respuesta vacía")
                val contentType = response.header("Content-Type") ?: "desconocido"
                if (contentType.contains("text/html", ignoreCase = true)) {
                    return Pair(null, "Bloqueo HTML ($contentType)")
                }

                val contentLength = body.contentLength()
                var totalRead = 0L
                body.byteStream().use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(8192)
                        var bytesRead: Int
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
                if (contentLength > 0 && totalRead < contentLength) {
                    return Pair(null, "Descarga incompleta ($totalRead de $contentLength bytes)")
                }
                Pair(tempFile, "OK (${tempFile.length() / 1024} KB)")
            }
        } catch (e: Exception) {
            Pair(null, e.message ?: "Error de red")
        }
    }

    private fun downloadViaSystemDownloadManager(captured: CapturedDownload): Pair<File?, String> {
        return try {
            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val fileName = "flow_dm_${System.currentTimeMillis()}.pkg"
            val destFile = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), fileName)
            if (destFile.exists()) destFile.delete()

            val request = DownloadManager.Request(Uri.parse(captured.url)).apply {
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_HIDDEN)
                addRequestHeader("User-Agent", captured.userAgent.ifEmpty { fireTvUserAgent })
                if (captured.referer.isNotEmpty()) addRequestHeader("Referer", captured.referer)
                if (captured.cookies.isNotEmpty()) addRequestHeader("Cookie", captured.cookies)
                setDestinationUri(Uri.fromFile(destFile))
            }

            val downloadId = dm.enqueue(request)
            var attempts = 0
            while (attempts < 90) {
                Thread.sleep(1000)
                attempts++
                val query = DownloadManager.Query().setFilterById(downloadId)
                dm.query(query)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val status = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        val total = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        val soFar = cursor.getLong(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        if (total > 0) {
                            val pct = ((soFar * 100) / total).toInt()
                            runOnUiThread { progressBar.progress = pct }
                        }
                        if (status == DownloadManager.STATUS_SUCCESSFUL && destFile.exists()) {
                            return Pair(destFile, "OK DM")
                        } else if (status == DownloadManager.STATUS_FAILED) {
                            val reason = cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                            return Pair(null, "DM Error $reason")
                        }
                    }
                }
            }
            dm.remove(downloadId)
            Pair(null, "DM Timeout")
        } catch (e: Exception) {
            Pair(null, "DM Excepción: ${e.message}")
        }
    }

    private fun parseAndValidateSingleApk(apkFile: File): ParsedApkUnit? {
        return try {
            var hasManifest = false
            ZipInputStream(apkFile.inputStream()).use { zis ->
                var entry = zis.nextEntry
                val buf = ByteArray(8192)
                while (entry != null) {
                    if (entry.name == "AndroidManifest.xml") hasManifest = true
                    while (zis.read(buf) != -1) { }
                    entry = zis.nextEntry
                }
            }
            if (!hasManifest) return null

            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }

            val lower = apkFile.name.lowercase()
            val isBaseByName = !lower.startsWith("config.") && !lower.contains("split_config")

            if (info != null) {
                val appInfo = info.applicationInfo
                val minSdk = if (appInfo != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) appInfo.minSdkVersion else 1
                ParsedApkUnit(apkFile, info.packageName ?: "", isBaseByName, minSdk)
            } else {
                ParsedApkUnit(apkFile, "", isBaseByName, 1)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun installUniversalPackage(downloadedFile: File, versionLabel: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                withContext(Dispatchers.Main) { txtStatus.text = "Analizando estructura de $versionLabel (${downloadedFile.length() / (1024 * 1024)} MB)..." }
                val workDir = File(cacheDir, "updates/unpacked").apply {
                    deleteRecursively()
                    mkdirs()
                }

                var hasRootManifest = false
                val extractedApks = mutableListOf<File>()
                val zipEntries = mutableListOf<String>()

                ZipInputStream(downloadedFile.inputStream()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        zipEntries.add(entry.name)
                        if (!entry.isDirectory) {
                            if (entry.name == "AndroidManifest.xml") hasRootManifest = true
                            if (entry.name.endsWith(".apk", ignoreCase = true)) {
                                val outFile = File(workDir, File(entry.name).name)
                                FileOutputStream(outFile).use { zis.copyTo(it) }
                                extractedApks.add(outFile)
                            }
                        }
                        entry = zis.nextEntry
                    }
                }

                val candidateFiles = if (extractedApks.isNotEmpty()) {
                    extractedApks
                } else if (hasRootManifest) {
                    val singleCopy = File(workDir, "base.apk")
                    downloadedFile.copyTo(singleCopy, overwrite = true)
                    listOf(singleCopy)
                } else {
                    emptyList()
                }

                if (candidateFiles.isEmpty()) {
                    cleanTempUpdates()
                    withContext(Dispatchers.Main) {
                        txtStatus.text = "Paquete sin APKs válidos. Entradas: ${zipEntries.take(4)}"
                    }
                    return@launch
                }

                val parsedUnits = candidateFiles.mapNotNull { parseAndValidateSingleApk(it) }
                if (parsedUnits.isEmpty()) {
                    cleanTempUpdates()
                    withContext(Dispatchers.Main) {
                        txtStatus.text = "ZIP truncado o sin AndroidManifest.xml (${downloadedFile.length() / 1024} KB)."
                    }
                    return@launch
                }

                val baseUnit = parsedUnits.firstOrNull { it.isBaseApk } ?: parsedUnits.first()
                if (baseUnit.minSdk > Build.VERSION.SDK_INT) {
                    cleanTempUpdates()
                    withContext(Dispatchers.Main) {
                        txtStatus.text = "Incompatible: $versionLabel pide Android API ${baseUnit.minSdk} (Fire TV es API ${Build.VERSION.SDK_INT})."
                    }
                    return@launch
                }

                val primaryAbi = Build.SUPPORTED_ABIS.firstOrNull()?.replace("-", "_") ?: "armeabi_v7a"
                val allAbis = listOf("armeabi_v7a", "arm64_v8a", "x86", "x86_64")
                val allDpis = listOf("ldpi", "mdpi", "tvdpi", "hdpi", "xhdpi", "xxhdpi", "xxxhdpi")

                val rawSplits = parsedUnits.filter { it.file != baseUnit.file }.map { it.file }
                val cpuSplits = rawSplits.filter { f -> allAbis.any { f.name.lowercase().contains(it) } }
                val keptCpu = if (cpuSplits.size > 1) {
                    listOf(cpuSplits.firstOrNull { it.name.lowercase().contains(primaryAbi.lowercase()) } ?: cpuSplits.first())
                } else cpuSplits

                val dpiSplits = rawSplits.filter { f -> allDpis.any { f.name.lowercase().contains(it) } }
                val keptDpi = if (dpiSplits.size > 1) {
                    listOf(dpiSplits.firstOrNull { it.name.lowercase().contains("tvdpi") || it.name.lowercase().contains("xhdpi") } ?: dpiSplits.first())
                } else dpiSplits

                val otherSplits = rawSplits.filter { f ->
                    allAbis.none { f.name.lowercase().contains(it) } && allDpis.none { f.name.lowercase().contains(it) }
                }

                val finalApks = listOf(baseUnit.file) + keptCpu + keptDpi + otherSplits

                val extBase = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "flow_fallback_base.apk")
                baseUnit.file.copyTo(extBase, overwrite = true)

                pendingFallbackBaseApk = extBase
                pendingAllApks = finalApks
                currentInstallStage = 1

                val labelPkg = baseUnit.packageName.ifEmpty { "Flow TV" }
                withContext(Dispatchers.Main) {
                    txtStatus.text = "Instalando $labelPkg (${finalApks.size} archivo/s, Motor 1/3)..."
                    launchSessionInstall(finalApks, baseUnit.packageName)
                }
            } catch (e: Exception) {
                cleanTempUpdates()
                withContext(Dispatchers.Main) {
                    txtStatus.text = "Error preparando instalación: ${e.message}"
                }
            }
        }
    }

    private fun launchSessionInstall(apks: List<File>, pkgName: String = "") {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val installer = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    if (pkgName.isNotEmpty()) setAppPackageName(pkgName)
                }
                val sessionId = installer.createSession(params)
                val session = installer.openSession(sessionId)

                for (apk in apks) {
                    apk.inputStream().use { input ->
                        session.openWrite(apk.name, 0, apk.length()).use { output ->
                            input.copyTo(output)
                            session.fsync(output)
                        }
                    }
                }

                val callbackIntent = Intent(this@MainActivity, MainActivity::class.java).apply {
                    action = "com.nicolas.flowupdater.INSTALL_COMPLETE"
                    addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
                }
                val pendingIntent = PendingIntent.getActivity(
                    this@MainActivity, sessionId, callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pendingIntent.intentSender)
            } catch (e: Exception) {
                val baseApk = pendingFallbackBaseApk
                if (baseApk != null && baseApk.exists()) {
                    withContext(Dispatchers.Main) {
                        txtStatus.text = "Sesión falló (${e.message}), pasando a instalador clásico..."
                        launchClassicIntentInstall(baseApk)
                    }
                } else {
                    cleanTempUpdates()
                    withContext(Dispatchers.Main) { txtStatus.text = "Error en sesión: ${e.message}" }
                }
            }
        }
    }

    private fun launchClassicIntentInstall(apkFile: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apkFile)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (e: Exception) {
            cleanTempUpdates()
            txtStatus.text = "Error abriendo instalador clásico: ${e.message}"
        }
    }
}
