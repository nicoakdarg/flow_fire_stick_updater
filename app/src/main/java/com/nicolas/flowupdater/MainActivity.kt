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
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume

data class FlowRelease(
    val versionName: String,
    val source: String,
    val targetUrl: String,
    val fallbackUrl: String? = null,
    val isDirectDownload: Boolean = false
)

class MainActivity : AppCompatActivity() {

    // Lista amplia de posibles package names históricos, actuales y futuros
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
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupUi()
        checkInstalledFlow()
        fetchLatestVersions()
    }

    override fun onResume() {
        super.onResume()
        checkInstalledFlow()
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

        headerRow.addView(title)
        headerRow.addView(activeWebView)

        txtInstalled = TextView(this).apply {
            textSize = 16f
            setTextColor(0xFF4ADE80.toInt())
            setPadding(0, 8, 0, 16)
        }

        val btnRefresh = Button(this).apply {
            text = "Buscar últimas 5 versiones"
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

    // Combina paquetes conocidos + cualquier paquete instalado en el Fire TV que contenga "flow"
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

    private suspend fun loadHtmlViaWebView(targetUrl: String): String =
        suspendCancellableCoroutine { cont ->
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
            txtStatus.text = "Buscando en múltiples fuentes (Best-Effort)..."
            listContainer.removeAllViews()
            progressBar.progress = 0

            val results = mutableListOf<FlowRelease>()
            val debugNotes = mutableListOf<String>()
            val candidates = getCandidatePackages()

            // 1. Catálogo abierto (por package name exacto + búsqueda abierta por nombre)
            val repoReleases = withContext(Dispatchers.IO) {
                fetchFromOpenCatalog(candidates, debugNotes)
            }
            results.addAll(repoReleases)

            // 2. APKPure (múltiples rutas e idiomas para cada package candidato)
            if (results.size < 5) {
                txtStatus.text = "Consultando APKPure..."
                val apkPureUrls = mutableListOf<Pair<String, String>>()
                for (pkg in candidates.take(3)) {
                    apkPureUrls.add(pkg to "https://apkpure.com/es/flow-android-tv/$pkg/versions")
                    apkPureUrls.add(pkg to "https://apkpure.com/flow-android-tv/$pkg/versions")
                }

                for ((pkg, url) in apkPureUrls) {
                    if (results.size >= 5) break
                    val html = loadHtmlViaWebView(url)
                    if (html.isNotEmpty()) {
                        val doc = Jsoup.parse(html, "https://apkpure.com")
                        val items = doc.select("a.ver_download_link, ul.ver-wrap li a, a[data-dt-version]")
                        for (el in items) {
                            val ver = el.attr("data-dt-version").ifEmpty {
                                el.select(".ver-item-n").text().ifEmpty { el.text().trim() }
                            }
                            val verCode = el.attr("data-dt-versioncode")
                            val href = el.absUrl("href")

                            if (ver.isNotEmpty() && results.none { it.versionName.contains(ver) }) {
                                if (verCode.isNotEmpty()) {
                                    val apkCdn = "https://d.apkpure.com/b/APK/$pkg?versionCode=$verCode"
                                    val xapkCdn = "https://d.apkpure.com/b/XAPK/$pkg?versionCode=$verCode"
                                    results.add(FlowRelease("v$ver", "APKPure CDN", apkCdn, xapkCdn, isDirectDownload = true))
                                } else if (href.isNotEmpty()) {
                                    results.add(FlowRelease("v$ver", "APKPure", href, null, isDirectDownload = false))
                                }
                            }
                            if (results.size >= 5) break
                        }
                    }
                }
                if (results.isEmpty()) debugNotes.add("APKPure sin nodos")
            }

            // 3. APKMirror (múltiples desarrolladores y slugs)
            if (results.size < 5) {
                txtStatus.text = "Consultando APKMirror..."
                val apkMirrorUrls = listOf(
                    "https://www.apkmirror.com/apk/cablevision-fibertel/flow-android-tv-android-tv/",
                    "https://www.apkmirror.com/apk/cablevision-fibertel/flow-android-tv/",
                    "https://www.apkmirror.com/apk/telecom-argentina-s-a/flow-android-tv/",
                    "https://www.apkmirror.com/apk/telecom-argentina-s-a/flow-android-tv-android-tv/"
                )
                for (u in apkMirrorUrls) {
                    if (results.size >= 5) break
                    val html = loadHtmlViaWebView(u)
                    if (html.isNotEmpty()) {
                        val doc = Jsoup.parse(html, "https://www.apkmirror.com")
                        val rows = doc.select("div.appRow a.fontBlack, h5.appRowTitle a")
                        for (el in rows) {
                            val title = el.text().trim()
                            val href = el.absUrl("href")
                            if (href.contains("flow") && results.none { it.targetUrl == href || it.versionName == title }) {
                                results.add(FlowRelease(title, "APKMirror", href, null, isDirectDownload = false))
                            }
                            if (results.size >= 5) break
                        }
                    }
                }
                if (results.isEmpty()) debugNotes.add("APKMirror sin nodos")
            }

            // 4. Uptodown (respaldo adicional)
            if (results.size < 5) {
                txtStatus.text = "Consultando Uptodown..."
                val uptodownUrls = listOf(
                    "https://flow-android-tv.ar.uptodown.com/android/versions",
                    "https://flow-android-tv.en.uptodown.com/android/versions"
                )
                for (u in uptodownUrls) {
                    if (results.size >= 5) break
                    val html = loadHtmlViaWebView(u)
                    if (html.isNotEmpty()) {
                        val doc = Jsoup.parse(html, u)
                        val rows = doc.select("div#versions-items-list div[data-url], div.version")
                        for (el in rows) {
                            val ver = el.select("span.version").text().ifEmpty { el.text().trim() }
                            val href = el.attr("data-url").ifEmpty { el.select("a").firstOrNull()?.absUrl("href") ?: "" }
                            if (ver.isNotEmpty() && href.isNotEmpty() && results.none { it.versionName.contains(ver) }) {
                                results.add(FlowRelease("v$ver", "Uptodown", href, null, isDirectDownload = false))
                            }
                            if (results.size >= 5) break
                        }
                    }
                }
            }

            if (results.isEmpty()) {
                txtStatus.text = "Sin resultados (${debugNotes.joinToString(" | ")})."
                return@launch
            }

            txtStatus.text = "Selecciona una versión para descargar e instalar:"
            results.take(5).forEachIndexed { index, release ->
                val itemBtn = Button(this@MainActivity).apply {
                    text = "${index + 1}. Flow Android TV ${release.versionName}  [${release.source}]"
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 12, 0, 12) }

                    setOnClickListener { startUpdateFlow(release) }
                }
                listContainer.addView(itemBtn)
                if (index == 0) itemBtn.requestFocus()
            }
        }
    }

    private fun fetchFromOpenCatalog(candidates: List<String>, debugNotes: MutableList<String>): List<FlowRelease> {
        val list = mutableListOf<FlowRelease>()

        // Paso A: Probar package names directos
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
                        val verName = latestFile.optString("vername")
                        val apkPath = latestFile.optString("path")
                        if (verName.isNotEmpty() && apkPath.isNotEmpty() && list.none { it.versionName == "v$verName" }) {
                            list.add(FlowRelease("v$verName", "Catálogo TV", apkPath, null, isDirectDownload = true))
                        }
                    }

                    if (appId > 0 && list.size < 5) {
                        val histUrl = "https://ws75.aptoide.com/api/7/app/getVersions?app_id=$appId&limit=6"
                        val histReq = Request.Builder().url(histUrl).header("User-Agent", fireTvUserAgent).build()
                        client.newCall(histReq).execute().use { hResp ->
                            val hJson = JSONObject(hResp.body?.string() ?: return@use)
                            val nodes = hJson.optJSONObject("datalist")?.optJSONArray("list")
                            if (nodes != null) {
                                for (i in 0 until nodes.length()) {
                                    val f = nodes.getJSONObject(i).optJSONObject("file") ?: continue
                                    val vName = f.optString("vername")
                                    val vPath = f.optString("path")
                                    if (vName.isNotEmpty() && vPath.isNotEmpty() && list.none { it.versionName == "v$vName" }) {
                                        list.add(FlowRelease("v$vName", "Catálogo TV", vPath, null, isDirectDownload = true))
                                    }
                                    if (list.size >= 5) break
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
            if (list.size >= 5) return list
        }

        // Paso B: Si sigue vacío, búsqueda dinámica por nombre ("Flow Android TV")
        if (list.isEmpty()) {
            try {
                val searchUrl = "https://ws75.aptoide.com/api/7/apps/search?query=Flow+Android+TV&limit=10"
                val req = Request.Builder().url(searchUrl).header("User-Agent", fireTvUserAgent).build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val sJson = JSONObject(resp.body?.string() ?: return@use)
                        val items = sJson.optJSONObject("datalist")?.optJSONArray("list")
                        if (items != null) {
                            for (i in 0 until items.length()) {
                                val app = items.getJSONObject(i)
                                val pkg = app.optString("package").lowercase()
                                if (pkg.contains("flow") && (pkg.contains("tv") || pkg.contains("cablevision") || pkg.contains("personal"))) {
                                    val f = app.optJSONObject("file") ?: continue
                                    val vName = f.optString("vername")
                                    val vPath = f.optString("path")
                                    if (vName.isNotEmpty() && vPath.isNotEmpty() && list.none { it.versionName == "v$vName" }) {
                                        list.add(FlowRelease("v$vName ($pkg)", "Catálogo Search", vPath, null, isDirectDownload = true))
                                    }
                                }
                                if (list.size >= 5) break
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                debugNotes.add("Catálogo err: ${e.javaClass.simpleName}")
            }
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
            var downloadedFile: File?

            if (release.isDirectDownload) {
                txtStatus.text = "Descargando ${release.versionName}..."
                downloadedFile = withContext(Dispatchers.IO) {
                    downloadDirectFile(release.targetUrl, "https://apkpure.com/", "")
                        ?: release.fallbackUrl?.let { downloadDirectFile(it, "https://apkpure.com/", "") }
                }
            } else {
                txtStatus.text = "Resolviendo descarga de ${release.versionName}..."
                val detailHtml = loadHtmlViaWebView(release.targetUrl)
                val cookies = CookieManager.getInstance().getCookie(release.targetUrl) ?: ""
                                downloadedFile = withContext(Dispatchers.IO) {
                    downloadBinaryFromHtml(detailHtml, release.targetUrl, cookies)
                }
            }

            if (downloadedFile == null) {
                txtStatus.text = "Falló la descarga desde ${release.source}. Prueba otra versión."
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

    private fun downloadBinaryFromHtml(html: String, baseUrl: String, cookies: String): File? {
        val doc = Jsoup.parse(html, baseUrl)
        val directUrl = doc.select(
            "a#download_link, a.downloadButton, button#detail-download-button, a[href*='d.apkpure.com'], a[href*='download.php'], a[href*='dw.uptodown.com']"
        ).firstOrNull()?.absUrl("href") ?: return null
        return downloadDirectFile(directUrl, baseUrl, cookies)
    }

    private fun downloadDirectFile(directUrl: String, referer: String, cookies: String): File? {
        try {
            val reqBuilder = Request.Builder()
                .url(directUrl)
                .header("User-Agent", fireTvUserAgent)
            if (referer.isNotEmpty()) reqBuilder.header("Referer", referer)
            if (cookies.isNotEmpty()) reqBuilder.header("Cookie", cookies)

            val response = client.newCall(reqBuilder.build()).execute()
            if (!response.isSuccessful) return null

            val body = response.body ?: return null
            val contentType = response.header("Content-Type") ?: ""
            if (contentType.contains("text/html", ignoreCase = true)) return null

            val contentLength = body.contentLength()
            val dir = File(cacheDir, "updates").apply { mkdirs() }
            val contentDisp = response.header("Content-Disposition") ?: ""
            val isBundle = directUrl.contains("xapk", true) ||
                directUrl.contains("apkm", true) ||
                contentDisp.contains("xapk", true) ||
                contentDisp.contains("apkm", true)

            val outFile = File(dir, if (isBundle) "flow_update.xapk" else "flow_update.apk")

            body.byteStream().use { input ->
                FileOutputStream(outFile).use { output ->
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
            if (outFile.length() < 500_000L) return null
            return outFile
        } catch (e: Exception) {
            e.printStackTrace()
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
                val extractDir = File(cacheDir, "updates/extracted").apply {
                    deleteRecursively()
                    mkdirs()
                }
                val apkFiles = mutableListOf<File>()

                ZipInputStream(bundleFile.inputStream()).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.endsWith(".apk")) {
                            val outApk = File(extractDir, File(entry.name).name)
                            FileOutputStream(outApk).use { zis.copyTo(it) }
                            apkFiles.add(outApk)
                        }
                        entry = zis.nextEntry
                    }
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

                val callbackIntent = Intent(this@MainActivity, MainActivity::class.java)
                val pendingIntent = PendingIntent.getActivity(
                    this@MainActivity,
                    sessionId,
                    callbackIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(pendingIntent.intentSender)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    txtStatus.text = "Error instalando bundle: ${e.message}"
                }
            }
        }
    }
}
