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
import android.view.View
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
import org.json.JSONTokener
import org.jsoup.Jsoup
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipInputStream
import kotlin.coroutines.resume

data class FlowRelease(
    val versionName: String,
    val source: String,
    val detailUrl: String
)

class MainActivity : AppCompatActivity() {

    private val flowPackages = listOf(
        "com.cablevision.flow.androidtv",
        "ar.com.personal.flow.tv"
    )

    private lateinit var txtStatus: TextView
    private lateinit var txtInstalled: TextView
    private lateinit var listContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var hiddenWebView: WebView

    private val fireTvUserAgent =
        "Mozilla/5.0 (Linux; Android 11; AFTMM Build/RS8149) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Mobile Safari/537.36"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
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
            setPadding(48, 36, 48, 36)
            setBackgroundColor(0xFF10141D.toInt())
        }

        val title = TextView(this).apply {
            text = "Flow Updater — Fire TV 4K"
            textSize = 24f
            setTextColor(0xFFFFFFFF.toInt())
        }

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

        hiddenWebView = WebView(this).apply {
            visibility = View.GONE
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = fireTvUserAgent
        }
        CookieManager.getInstance().setAcceptCookie(true)

        val scroll = ScrollView(this)
        listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        scroll.addView(listContainer)

        root.addView(title)
        root.addView(txtInstalled)
        root.addView(btnRefresh)
        root.addView(txtStatus)
        root.addView(progressBar)
        root.addView(hiddenWebView)
        root.addView(scroll)

        setContentView(root)
    }

    private fun getInstalledFlowPackage(): Pair<String, String>? {
        for (pkg in flowPackages) {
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
            hiddenWebView.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    lifecycleScope.launch {
                        // Espera breve por si hay reto JS de Cloudflare
                        delay(3500)
                        hiddenWebView.evaluateJavascript("document.documentElement.outerHTML") { rawHtml ->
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
            hiddenWebView.loadUrl(targetUrl)
        }

    private fun fetchLatestVersions() {
        lifecycleScope.launch {
            txtStatus.text = "Consultando APKPure y APKMirror (resolviendo verificación)..."
            listContainer.removeAllViews()

            val results = mutableListOf<FlowRelease>()

            // 1. Intentar APKPure
            val apkPureHtml = loadHtmlViaWebView("https://apkpure.com/ar/flow-android-tv/com.cablevision.flow.androidtv/versions")
            if (apkPureHtml.isNotEmpty()) {
                val doc = Jsoup.parse(apkPureHtml, "https://apkpure.com")
                val items = doc.select("ul.ver-wrap li a.ver_download_link, a[href*='/download/']")
                for (el in items) {
                    val ver = el.attr("data-dt-version").ifEmpty { el.text().trim() }
                    val href = el.absUrl("href")
                    if (href.isNotEmpty() && ver.isNotEmpty() && results.none { it.versionName == ver }) {
                        results.add(FlowRelease(ver, "APKPure", href))
                    }
                    if (results.size >= 5) break
                }
            }

            // 2. Completar con APKMirror si faltan
            if (results.size < 5) {
                val apkMirrorHtml = loadHtmlViaWebView("https://www.apkmirror.com/apk/telecom-argentina-s-a/flow-android-tv/")
                if (apkMirrorHtml.isNotEmpty()) {
                    val doc = Jsoup.parse(apkMirrorHtml, "https://www.apkmirror.com")
                    val rows = doc.select("div.appRow a.fontBlack")
                    for (el in rows) {
                        val title = el.text().trim()
                        val href = el.absUrl("href")
                        if (href.contains("flow-android-tv") && results.none { it.detailUrl == href }) {
                            results.add(FlowRelease(title, "APKMirror", href))
                        }
                        if (results.size >= 5) break
                    }
                }
            }

            if (results.isEmpty()) {
                txtStatus.text = "No se encontraron versiones. Verifica conexión a internet y reintenta."
                return@launch
            }

            txtStatus.text = "Selecciona una versión para actualizar:"
            results.take(5).forEachIndexed { index, release ->
                val itemBtn = Button(this@MainActivity).apply {
                    text = "${index + 1}. ${release.versionName}  [${release.source}]"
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
            txtStatus.text = "Buscando enlace directo de descarga para ${release.versionName}..."
            val detailHtml = loadHtmlViaWebView(release.detailUrl)
            val cookies = CookieManager.getInstance().getCookie(release.detailUrl) ?: ""

            val downloadedFile = withContext(Dispatchers.IO) {
                downloadBinaryFromHtml(detailHtml, release.detailUrl, cookies)
            }

            if (downloadedFile == null) {
                txtStatus.text = "No se pudo descargar el archivo desde ${release.source}. Prueba otra versión."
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
        try {
            val doc = Jsoup.parse(html, baseUrl)
            val directUrl = doc.select(
                "a#download_link, a.downloadButton, a[href*='d.apkpure.com'], a[href*='download.php']"
            ).firstOrNull()?.absUrl("href") ?: return null

            val request = Request.Builder()
                .url(directUrl)
                .header("User-Agent", fireTvUserAgent)
                .header("Cookie", cookies)
                .header("Referer", baseUrl)
                .build()

            val response = client.newCall(request).execute()
            if (!response.isSuccessful) return null

            val body = response.body ?: return null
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
                            launch(Dispatchers.Main) { progressBar.progress = pct }
                        }
                    }
                }
            }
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
