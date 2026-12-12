package com.nicolas.flowupdater

import android.annotation.SuppressLint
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
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONTokener
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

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
    private lateinit var btnRefresh: Button
    private lateinit var listScroll: ScrollView
    private lateinit var listContainer: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var browserPanel: LinearLayout
    private lateinit var txtBrowserHint: TextView
    private lateinit var activeWebView: WebView
    private lateinit var btnCloseBrowser: Button
    private lateinit var btnReloadBrowser: Button

    private var searchJob: Job? = null
    private var downloadJob: Job? = null
    private var activeBrowserCancelCallback: (() -> Unit)? = null

    private val fireTvUserAgent =
        "Mozilla/5.0 (Linux; Android 11; AFTMM Build/RS8149) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private lateinit var repository: ReleaseRepository
    private lateinit var downloadEngine: DownloadEngine
    private lateinit var installerEngine: ApkInstallerEngine
    private lateinit var installStateStore: InstallStateStore
    private val webViewBridge = WebViewDownloadBridge()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        repository = ReleaseRepository(client, fireTvUserAgent)
        downloadEngine = DownloadEngine(this, client, fireTvUserAgent)
        installerEngine = ApkInstallerEngine(this)
        installStateStore = InstallStateStore(this)

        setupUi()
        setupBackNavigation()

        checkInstalledFlow()
        val handledInstall = handleInstallerIntent(intent)
        if (!handledInstall) {
            downloadEngine.cleanTempUpdates()
            installStateStore.clear()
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

    override fun onDestroy() {
        searchJob?.cancel()
        downloadJob?.cancel()
        try {
            activeWebView.stopLoading()
            activeWebView.removeJavascriptInterface("FlowDownloader")
            activeWebView.destroy()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (browserPanel.visibility == View.VISIBLE) {
                    if (activeWebView.canGoBack()) {
                        activeWebView.goBack()
                    } else {
                        closeInteractiveBrowser()
                    }
                    return
                }
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        })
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
                    try {
                        startActivity(confirmIntent)
                    } catch (e: Exception) {
                        txtStatus.text = "No se pudo abrir confirmación de instalación: ${e.message}"
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                installStateStore.clear()
                downloadEngine.cleanTempUpdates()
                progressBar.progress = 100
                txtStatus.text = "¡Flow Android TV instalado correctamente y temporales eliminados!"
                checkInstalledFlow()
                if (listContainer.childCount == 0) {
                    fetchLatestVersions(preserveInitialStatus = true)
                }
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                installStateStore.clear()
                downloadEngine.cleanTempUpdates()
                progressBar.progress = 0
                txtStatus.text = "Instalación cancelada por el usuario."
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Código $status"
                val isConflict = status == PackageInstaller.STATUS_FAILURE_CONFLICT ||
                    msg.contains("INCOMPATIBLE", ignoreCase = true) ||
                    msg.contains("DOWNGRADE", ignoreCase = true) ||
                    msg.contains("SIGNATURE", ignoreCase = true)

                if (isConflict) {
                    val installed = getInstalledFlowPackage()
                    if (installed != null) {
                        txtStatus.text = "Conflicto de firma o downgrade con ${installed.first}. Desinstalá la versión actual y volvé a intentar."
                        try {
                            startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${installed.first}")))
                        } catch (_: Exception) {
                        }
                        return true
                    }
                }

                val stage = installStateStore.loadStage()
                val hasRequiredSplits = installStateStore.hasRequiredSplits()
                val baseApk = installStateStore.loadBaseApk()
                val pkgName = installStateStore.packageName()

                if (!hasRequiredSplits && baseApk != null && stage == 1) {
                    txtStatus.text = "Reintentando instalación de APK único (Motor 2/3)..."
                    installStateStore.updateStage(2)
                    val res = installerEngine.launchSessionInstall(listOf(baseApk), pkgName)
                    if (res.isFailure) {
                        fallbackToClassicOrReport(baseApk, res.exceptionOrNull()?.message ?: msg)
                    }
                } else if (!hasRequiredSplits && baseApk != null && stage in 1..2) {
                    fallbackToClassicOrReport(baseApk, msg)
                } else {
                    installStateStore.clear()
                    downloadEngine.cleanTempUpdates()
                    progressBar.progress = 0
                    txtStatus.text = if (hasRequiredSplits) {
                        "Instalación de bundle rechazada ($msg, código $status). Probá otra versión o fuente."
                    } else {
                        "Instalación rechazada: $msg (código $status)"
                    }
                }
            }
        }
        return true
    }

    private fun fallbackToClassicOrReport(baseApk: java.io.File, priorError: String) {
        txtStatus.text = "Reintentando con instalador clásico del sistema (Motor 3/3)..."
        installStateStore.updateStage(3)
        val classic = installerEngine.launchClassicIntentInstall(baseApk)
        if (classic.isFailure) {
            installStateStore.clear()
            downloadEngine.cleanTempUpdates()
            txtStatus.text = "Instalación rechazada ($priorError) y fallo instalador clásico: ${classic.exceptionOrNull()?.message}"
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

        btnRefresh = Button(this).apply {
            text = "Buscar últimas 10 versiones"
            isFocusable = true
            setOnClickListener {
                downloadJob?.cancel()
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

        browserPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val browserControls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 6, 0, 6)
        }

        btnCloseBrowser = Button(this).apply {
            text = "Cancelar y volver"
            isFocusable = true
            setOnClickListener { closeInteractiveBrowser() }
        }

        btnReloadBrowser = Button(this).apply {
            text = "Recargar página"
            isFocusable = true
            setOnClickListener { activeWebView.reload() }
        }

        txtBrowserHint = TextView(this).apply {
            text = "Navegá hasta el botón de descarga"
            textSize = 13f
            setTextColor(0xFFCBD5E1.toInt())
            setPadding(16, 8, 8, 8)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        browserControls.addView(btnCloseBrowser)
        browserControls.addView(btnReloadBrowser)
        browserControls.addView(txtBrowserHint)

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
        activeWebView.addJavascriptInterface(webViewBridge, "FlowDownloader")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(activeWebView, true)

        browserPanel.addView(browserControls)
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
        } catch (_: Exception) {
        }
        return candidates.toList()
    }

    private fun getInstalledFlowPackage(): Pair<String, String>? {
        for (pkg in getCandidatePackages()) {
            try {
                val info = packageManager.getPackageInfo(pkg, 0)
                return Pair(pkg, info.versionName ?: "Desconocida")
            } catch (_: PackageManager.NameNotFoundException) {
            }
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

    private suspend fun fetchHtmlResilient(url: String, readySelectorJs: String): String {
        val fastHtml = withContext(Dispatchers.IO) { repository.tryFetchHtmlWithOkHttp(url) }
        if (!fastHtml.isNullOrBlank()) return fastHtml
        return loadHtmlViaWebView(url, readySelectorJs)
    }

    private suspend fun loadHtmlViaWebView(targetUrl: String, readySelectorJs: String): String {
        val result = withTimeoutOrNull(14_000L) {
            suspendCancellableCoroutine<String> { cont ->
                var pageFinished = false
                var failed = false

                cont.invokeOnCancellation {
                    runOnUiThread { activeWebView.stopLoading() }
                }

                activeWebView.setDownloadListener(null)
                activeWebView.webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (pageFinished || failed || !cont.isActive) return
                        pageFinished = true
                        lifecycleScope.launch {
                            var capturedHtml = ""
                            for (attempt in 0 until 12) {
                                ensureActive()
                                if (!cont.isActive) return@launch
                                delay(if (attempt == 0) 600L else 500L)
                                val ready = evaluateBooleanJs("Boolean(document.querySelector($readySelectorJs))")
                                val html = evaluateOuterHtml()
                                if (ready && !ReleaseRepository.looksLikeBotChallenge(html)) {
                                    capturedHtml = html
                                    break
                                }
                                if (attempt == 11) {
                                    capturedHtml = html
                                }
                            }
                            if (cont.isActive) cont.resume(capturedHtml)
                        }
                    }

                    override fun onReceivedError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        error: WebResourceError?
                    ) {
                        if (request?.isForMainFrame == true && cont.isActive) {
                            failed = true
                            cont.resume("")
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?
                    ) {
                        val code = errorResponse?.statusCode ?: 0
                        // 403/503 pueden ser challenges de Cloudflare que se resuelven con JS; 404/500/502/504 no
                        if (request?.isForMainFrame == true && (code == 404 || code >= 500 && code != 503)) {
                            if (cont.isActive) {
                                failed = true
                                cont.resume("")
                            }
                        }
                    }
                }
                activeWebView.loadUrl(targetUrl)
            }
        }
        if (result == null) {
            activeWebView.stopLoading()
            return ""
        }
        return result
    }

    private suspend fun evaluateBooleanJs(expr: String): Boolean =
        suspendCancellableCoroutine { cont ->
            activeWebView.evaluateJavascript(expr) { res ->
                if (cont.isActive) cont.resume(res == "true")
            }
        }

    private suspend fun evaluateOuterHtml(): String =
        suspendCancellableCoroutine { cont ->
            activeWebView.evaluateJavascript("document.documentElement ? document.documentElement.outerHTML : ''") { rawHtml ->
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

    private fun fetchLatestVersions(preserveInitialStatus: Boolean = false) {
        searchJob?.cancel()
        searchJob = lifecycleScope.launch {
            if (!preserveInitialStatus) {
                txtStatus.text = "Buscando versiones en Catálogo TV..."
            }
            listContainer.removeAllViews()
            progressBar.progress = 0

            val results = mutableListOf<FlowRelease>()
            val candidates = getCandidatePackages()

            val openCatalogItems = withContext(Dispatchers.IO) { repository.fetchFromOpenCatalog(candidates) }
            results.addAll(openCatalogItems)
            if (results.isNotEmpty()) {
                renderReleaseList(
                    results,
                    if (preserveInitialStatus) txtStatus.text.toString() else "Mostrando Catálogo TV; consultando APKPure y APKMirror..."
                )
            }

            if (!preserveInitialStatus) {
                txtStatus.text = "Consultando APKPure..."
            }
            val apkPureUrls = listOf(
                "https://apkpure.com/es/flow-android-tv/ar.com.flow.androidtv/versions",
                "https://apkpure.com/flow-android-tv/ar.com.flow.androidtv/versions"
            )
            var apkPureAdded = 0
            for (url in apkPureUrls) {
                if (apkPureAdded >= 6) break
                val html = fetchHtmlResilient(url, "'ul.ver-wrap li, a.ver_download_link, a[data-dt-version]'")
                if (html.isNotEmpty()) {
                    val parsed = ReleaseRepository.parseApkPureHtml(html, "https://apkpure.com", maxItems = 6)
                    for (item in parsed) {
                        if (results.none { it.source == "APKPure" && it.versionName == item.versionName }) {
                            results.add(item)
                            apkPureAdded++
                        }
                    }
                }
            }
            if (results.isNotEmpty()) {
                renderReleaseList(
                    results,
                    if (preserveInitialStatus) txtStatus.text.toString() else "Consultando APKMirror..."
                )
            }

            if (!preserveInitialStatus) {
                txtStatus.text = "Consultando APKMirror..."
            }
            val apkMirrorUrls = listOf(
                "https://www.apkmirror.com/apk/cablevision-fibertel/flow-android-tv-android-tv/",
                "https://www.apkmirror.com/apk/cablevision-fibertel/flow-android-tv/",
                "https://www.apkmirror.com/apk/telecom-argentina-s-a/flow-android-tv/"
            )
            var apkMirrorAdded = 0
            for (u in apkMirrorUrls) {
                if (apkMirrorAdded >= 6) break
                val html = fetchHtmlResilient(u, "'div.appRow'")
                if (html.isNotEmpty()) {
                    val parsed = ReleaseRepository.parseApkMirrorHtml(html, "https://www.apkmirror.com", maxItems = 6)
                    for (item in parsed) {
                        if (results.none { it.source == "APKMirror" && it.versionName == item.versionName }) {
                            results.add(item)
                            apkMirrorAdded++
                        }
                    }
                }
            }

            if (results.isEmpty()) {
                if (!preserveInitialStatus) {
                    txtStatus.text = "No se encontraron versiones disponibles en este momento."
                }
                return@launch
            }

            val finalSorted = ReleaseRepository.mergeAndSortReleases(results, limit = 10)
            renderReleaseList(
                finalSorted,
                if (preserveInitialStatus) txtStatus.text.toString()
                else "Últimas ${finalSorted.size} versiones (Catálogo TV = descarga directa 1-clic):"
            )
        }
    }

    private fun renderReleaseList(releases: List<FlowRelease>, statusText: String) {
        val sorted = ReleaseRepository.mergeAndSortReleases(releases, limit = 10)
        val hadFocus = listContainer.findFocus() != null
        listContainer.removeAllViews()
        txtStatus.text = statusText
        sorted.forEachIndexed { index, release ->
            val modoTag = if (release.isDirectDownload) "Directo 1-Clic" else "Navegador"
            val itemBtn = Button(this).apply {
                text = "${index + 1}. Flow TV ${release.versionName}  •  ${release.releaseDate}  [${release.source} • $modoTag]"
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 8, 0, 8) }
                setOnClickListener { startUpdateFlow(release) }
            }
            listContainer.addView(itemBtn)
            if (index == 0 && !hadFocus && browserPanel.visibility != View.VISIBLE) {
                itemBtn.requestFocus()
            }
        }
    }

    private fun startUpdateFlow(release: FlowRelease) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
            txtStatus.text = "Activá 'Instalar aplicaciones desconocidas' para Flow Updater y volvé atrás."
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }

        // Cancelar búsqueda en curso para liberar activeWebView y evitar colisiones
        searchJob?.cancel()
        downloadJob?.cancel()

        downloadJob = lifecycleScope.launch {
            progressBar.progress = 0
            installStateStore.clear()
            downloadEngine.cleanTempUpdates()

            val updateProgress: (Int) -> Unit = { pct ->
                runOnUiThread { progressBar.progress = pct }
            }
            val updateStatus: (String) -> Unit = { msg ->
                runOnUiThread { txtStatus.text = msg }
            }

            val downloadResult: DownloadAttemptResult = if (release.isDirectDownload) {
                downloadEngine.downloadDirect(
                    release = release,
                    onStatus = updateStatus,
                    onProgress = updateProgress
                )
            } else {
                txtStatus.text = "Navegá hasta el botón de descarga en ${release.source} (captura automática)..."
                val captured = captureDownloadInteractively(release.targetUrl)
                if (captured == null) {
                    DownloadAttemptResult(null, "Navegación cancelada por el usuario")
                } else {
                    downloadEngine.downloadCapturedResilient(
                        captured = captured,
                        webView = activeWebView,
                        bridge = webViewBridge,
                        sourceName = release.source,
                        onStatus = updateStatus,
                        onProgress = updateProgress
                    )
                }
            }

            val downloadedFile = downloadResult.file
            if (downloadedFile == null) {
                downloadEngine.cleanTempUpdates()
                progressBar.progress = 0
                txtStatus.text = "Fallo en ${release.source}: ${downloadResult.diagnostic}"
                return@launch
            }

            txtStatus.text = "Verificando paquete (${downloadedFile.length() / (1024 * 1024)} MB, vía ${downloadResult.method})..."
            val planOutcome = withContext(Dispatchers.IO) {
                val outcome = installerEngine.prepareBundlePlan(downloadedFile, release.versionName)
                downloadedFile.delete()
                outcome
            }

            when (planOutcome) {
                is PrepareBundleOutcome.Failed -> {
                    downloadEngine.cleanTempUpdates()
                    progressBar.progress = 0
                    txtStatus.text = planOutcome.reason
                }
                is PrepareBundleOutcome.Ready -> {
                    val plan = planOutcome.plan
                    installStateStore.save(plan, stage = 1)
                    val labelPkg = plan.packageName.ifBlank { "Flow TV" }
                    txtStatus.text = "Instalando $labelPkg (${plan.allApksToInstall.size} archivo/s, Motor 1/3)..."
                    val sessionRes = withContext(Dispatchers.IO) {
                        installerEngine.launchSessionInstall(plan.allApksToInstall, plan.packageName)
                    }
                    if (sessionRes.isFailure) {
                        val errMsg = sessionRes.exceptionOrNull()?.message ?: "Error desconocido"
                        if (!plan.hasRequiredSplits) {
                            fallbackToClassicOrReport(plan.baseApk, errMsg)
                        } else {
                            installStateStore.clear()
                            downloadEngine.cleanTempUpdates()
                            txtStatus.text = "No se pudo iniciar sesión para bundle: $errMsg"
                        }
                    }
                }
            }
        }
    }

    private suspend fun captureDownloadInteractively(startUrl: String): CapturedDownload? =
        suspendCancellableCoroutine { cont ->
            var lastPageUrl = startUrl

            listScroll.visibility = View.GONE
            browserPanel.visibility = View.VISIBLE
            txtBrowserHint.text = "Cargando $startUrl..."
            activeWebView.requestFocus()

            activeBrowserCancelCallback = {
                activeWebView.setDownloadListener(null)
                if (cont.isActive) cont.resume(null)
            }

            cont.invokeOnCancellation {
                runOnUiThread {
                    activeWebView.setDownloadListener(null)
                    activeWebView.stopLoading()
                    browserPanel.visibility = View.GONE
                    listScroll.visibility = View.VISIBLE
                }
            }

            activeWebView.setDownloadListener { downloadUrl, userAgent, contentDisposition, mimetype, contentLength ->
                if (cont.isActive) {
                    val cookies = CookieManager.getInstance().getCookie(downloadUrl)
                        ?: CookieManager.getInstance().getCookie(lastPageUrl)
                        ?: ""
                    activeWebView.setDownloadListener(null)
                    activeWebView.stopLoading()
                    browserPanel.visibility = View.GONE
                    listScroll.visibility = View.VISIBLE
                    activeBrowserCancelCallback = null
                    cont.resume(
                        CapturedDownload(
                            url = downloadUrl,
                            userAgent = userAgent.orEmpty().ifBlank { fireTvUserAgent },
                            cookies = cookies,
                            referer = lastPageUrl,
                            mimeType = mimetype.orEmpty(),
                            contentDisposition = contentDisposition.orEmpty(),
                            expectedSizeBytes = contentLength
                        )
                    )
                }
            }

            activeWebView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return false
                    if (u.startsWith("http://") || u.startsWith("https://")) {
                        lastPageUrl = u
                        txtBrowserHint.text = u.take(70)
                        return false
                    }
                    return true
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!url.isNullOrBlank()) {
                        lastPageUrl = url
                        txtBrowserHint.text = "Tocá Descargar — ${url.take(55)}"
                    }
                }
            }

            activeWebView.loadUrl(startUrl)
        }
}
