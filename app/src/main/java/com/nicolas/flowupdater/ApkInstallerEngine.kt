package com.nicolas.flowupdater

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.ZipFile
import kotlin.math.abs

class InstallStateStore(context: Context) {
    private val prefs = context.getSharedPreferences("flow_install_state", Context.MODE_PRIVATE)

    fun save(plan: BundlePlan, stage: Int) {
        prefs.edit()
            .putString("base_apk", plan.baseApk.absolutePath)
            .putStringSet("all_apks", plan.allApksToInstall.map { it.absolutePath }.toSet())
            .putBoolean("has_required_splits", plan.hasRequiredSplits)
            .putBoolean("is_standalone", plan.isStandaloneApk)
            .putString("pkg_name", plan.packageName)
            .putInt("stage", stage)
            .apply()
    }

    fun updateStage(stage: Int) {
        prefs.edit().putInt("stage", stage).apply()
    }

    fun loadStage(): Int = prefs.getInt("stage", 0)

    fun loadBaseApk(): File? {
        val path = prefs.getString("base_apk", null) ?: return null
        return File(path).takeIf { it.exists() }
    }

    fun loadAllApks(): List<File> {
        val paths = prefs.getStringSet("all_apks", emptySet()) ?: emptySet()
        return paths.map { File(it) }.filter { it.exists() }
    }

    fun hasRequiredSplits(): Boolean = prefs.getBoolean("has_required_splits", false)

    fun packageName(): String = prefs.getString("pkg_name", "") ?: ""

    fun clear() {
        prefs.edit().clear().apply()
    }
}

sealed class PrepareBundleOutcome {
    data class Ready(val plan: BundlePlan) : PrepareBundleOutcome()
    data class Failed(val reason: String) : PrepareBundleOutcome()
}

class ApkInstallerEngine(private val context: Context) {

    fun installStagingDir(): File = File(context.filesDir, "updates").apply { mkdirs() }

    fun prepareBundlePlan(downloadedFile: File, versionLabel: String): PrepareBundleOutcome {
        val stagingDir = installStagingDir()
        stagingDir.deleteRecursively()
        stagingDir.mkdirs()

        val unpackedDir = File(stagingDir, "unpacked").apply { mkdirs() }

        return try {
            ZipFile(downloadedFile).use { zip ->
                val hasRootManifest = zip.getEntry("AndroidManifest.xml") != null
                val xapkManifestJson = zip.getEntry("manifest.json")?.let { entry ->
                    zip.getInputStream(entry).bufferedReader().use { it.readText() }
                }
                val apkmInfoJson = zip.getEntry("info.json")?.let { entry ->
                    zip.getInputStream(entry).bufferedReader().use { it.readText() }
                }

                val xapkMeta = parseXapkManifest(xapkManifestJson)
                val apkmMeta = parseApkmInfo(apkmInfoJson)

                val extractedApks = mutableListOf<File>()
                val entryNamesPreview = mutableListOf<String>()
                val canonicalUnpacked = unpackedDir.canonicalFile

                val entries = zip.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (entryNamesPreview.size < 6) entryNamesPreview.add(entry.name)
                    if (!entry.isDirectory && entry.name.endsWith(".apk", ignoreCase = true)) {
                        val safeName = sanitizeApkEntryName(entry.name, extractedApks.size)
                        val outFile = File(unpackedDir, safeName)
                        if (!outFile.canonicalPath.startsWith(canonicalUnpacked.canonicalPath + File.separator)) {
                            continue
                        }
                        zip.getInputStream(entry).use { input ->
                            BufferedOutputStream(FileOutputStream(outFile), 32 * 1024).use { output ->
                                input.copyTo(output)
                            }
                        }
                        extractedApks.add(outFile)
                    }
                }

                val isStandalone = extractedApks.isEmpty() && hasRootManifest
                val candidateFiles = when {
                    extractedApks.isNotEmpty() -> extractedApks
                    hasRootManifest -> {
                        val baseCopy = File(stagingDir, "flow_base_standalone.apk")
                        downloadedFile.copyTo(baseCopy, overwrite = true)
                        listOf(baseCopy)
                    }
                    else -> emptyList()
                }

                if (candidateFiles.isEmpty()) {
                    return PrepareBundleOutcome.Failed(
                        "Paquete sin APKs válidos. Entradas: ${entryNamesPreview.take(4)}"
                    )
                }

                val parsedUnits = candidateFiles.mapNotNull { apkFile ->
                    parseSingleApk(apkFile, xapkMeta, apkmMeta)
                }

                if (parsedUnits.isEmpty()) {
                    return PrepareBundleOutcome.Failed(
                        "Archivo corrupto o sin AndroidManifest.xml (${downloadedFile.length() / 1024} KB)."
                    )
                }

                val baseUnit = parsedUnits.firstOrNull { it.isBaseApk } ?: parsedUnits.first()
                val effectiveMinSdk = maxOf(
                    baseUnit.minSdk,
                    xapkMeta?.minSdk ?: 1,
                    apkmMeta?.minSdk ?: 1
                )
                if (effectiveMinSdk > Build.VERSION.SDK_INT) {
                    return PrepareBundleOutcome.Failed(
                        "Incompatible: $versionLabel pide Android API $effectiveMinSdk (Fire TV es API ${Build.VERSION.SDK_INT})."
                    )
                }

                val splitResult = selectSplitsForDevice(
                    units = parsedUnits,
                    baseUnit = baseUnit,
                    supportedAbis = Build.SUPPORTED_ABIS.toList(),
                    deviceDpi = context.resources.displayMetrics.densityDpi
                )
                if (splitResult.error != null) {
                    return PrepareBundleOutcome.Failed(splitResult.error)
                }

                // Copia del base APK en filesDir/updates para fallback FileProvider seguro
                val stableBase = File(stagingDir, "flow_install_base.apk")
                if (baseUnit.file.absolutePath != stableBase.absolutePath) {
                    baseUnit.file.copyTo(stableBase, overwrite = true)
                }

                val finalPackageName = baseUnit.packageName
                    .ifBlank { xapkMeta?.packageName.orEmpty() }
                    .ifBlank { apkmMeta?.packageName.orEmpty() }

                val finalApks = if (isStandalone) {
                    listOf(stableBase)
                } else {
                    splitResult.selectedApks
                }

                PrepareBundleOutcome.Ready(
                    BundlePlan(
                        packageName = finalPackageName,
                        baseApk = stableBase,
                        allApksToInstall = finalApks,
                        hasRequiredSplits = splitResult.hasRequiredSplits,
                        isStandaloneApk = isStandalone
                    )
                )
            }
        } catch (e: Exception) {
            PrepareBundleOutcome.Failed("Error leyendo paquete: ${e.message ?: "ZIP inválido"}")
        }
    }

    private fun parseSingleApk(
        apkFile: File,
        xapkMeta: XapkMeta?,
        apkmMeta: ApkmMeta?
    ): ParsedApkUnit? {
        return try {
            val hasManifest = ZipFile(apkFile).use { it.getEntry("AndroidManifest.xml") != null }
            if (!hasManifest) return null

            val pm = context.packageManager
            val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageArchiveInfo(apkFile.absolutePath, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }

            val pkgName = info?.packageName ?: ""
            val appInfo = info?.applicationInfo
            val minSdk = if (appInfo != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                appInfo.minSdkVersion
            } else {
                1
            }

            val fileName = apkFile.name
            val xapkId = xapkMeta?.splitIdByFileName?.get(fileName.lowercase(Locale.US))
            val isBase = when {
                xapkId != null -> xapkId.equals("base", ignoreCase = true)
                else -> isBaseApkByFileName(fileName, pkgName.ifBlank { apkmMeta?.packageName.orEmpty() })
            }

            val splitTag = xapkId ?: fileName
            ParsedApkUnit(
                file = apkFile,
                packageName = pkgName,
                isBaseApk = isBase,
                minSdk = minSdk,
                splitName = splitTag,
                abiTag = detectAbiTag(splitTag),
                dpiTag = detectDpiTag(splitTag)
            )
        } catch (_: Exception) {
            null
        }
    }

    fun launchSessionInstall(apks: List<File>, pkgName: String = ""): Result<Int> {
        val installer = context.packageManager.packageInstaller
        abandonStaleSessions(installer)

        var session: PackageInstaller.Session? = null
        var sessionId = -1
        return try {
            val totalSize = apks.sumOf { it.length() }.coerceAtLeast(0L)
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                if (pkgName.isNotBlank()) setAppPackageName(pkgName)
                if (totalSize > 0L) setSize(totalSize)
            }
            sessionId = installer.createSession(params)
            session = installer.openSession(sessionId)

            for (apk in apks) {
                apk.inputStream().use { input ->
                    session.openWrite(apk.name, 0, apk.length()).use { output ->
                        input.copyTo(output)
                        session.fsync(output)
                    }
                }
            }

            val callbackIntent = Intent(context, MainActivity::class.java).apply {
                action = ACTION_INSTALL_RESULT
                addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val pendingFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                sessionId,
                callbackIntent,
                pendingFlags
            )
            session.commit(pendingIntent.intentSender)
            session.close()
            Result.success(sessionId)
        } catch (e: Exception) {
            try { session?.abandon() } catch (_: Exception) {}
            try { session?.close() } catch (_: Exception) {}
            if (sessionId >= 0) {
                try { installer.abandonSession(sessionId) } catch (_: Exception) {}
            }
            Result.failure(e)
        }
    }

    fun launchClassicIntentInstall(apkFile: File): Result<Unit> {
        return try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun abandonStaleSessions(installer: PackageInstaller) {
        try {
            for (info in installer.mySessions) {
                if (!info.isActive) {
                    try { installer.abandonSession(info.sessionId) } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val ACTION_INSTALL_RESULT = "com.nicolas.flowupdater.INSTALL_RESULT"

        private val ABI_ORDER = listOf(
            "arm64_v8a",
            "armeabi_v7a",
            "armeabi",
            "x86_64",
            "x86",
            "mips64",
            "mips"
        )

        private val DPI_BUCKETS = mapOf(
            "ldpi" to 120,
            "mdpi" to 160,
            "tvdpi" to 213,
            "hdpi" to 240,
            "xhdpi" to 320,
            "xxhdpi" to 480,
            "xxxhdpi" to 640
        )

        data class SplitSelectionResult(
            val selectedApks: List<File>,
            val hasRequiredSplits: Boolean,
            val error: String? = null
        )

        data class XapkMeta(
            val packageName: String,
            val minSdk: Int,
            val splitIdByFileName: Map<String, String>
        )

        data class ApkmMeta(
            val packageName: String,
            val minSdk: Int
        )

        fun parseXapkManifest(jsonText: String?): XapkMeta? {
            if (jsonText.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(jsonText)
                val pkg = obj.optString("package_name", "")
                val minSdk = obj.optString("min_sdk_version", "1").toIntOrNull() ?: 1
                val map = mutableMapOf<String, String>()
                val splits = obj.optJSONArray("split_apks")
                if (splits != null) {
                    for (i in 0 until splits.length()) {
                        val s = splits.optJSONObject(i) ?: continue
                        val file = s.optString("file", "").substringAfterLast('/').lowercase(Locale.US)
                        val id = s.optString("id", "")
                        if (file.isNotBlank() && id.isNotBlank()) {
                            map[file] = id
                        }
                    }
                }
                XapkMeta(pkg, minSdk, map)
            } catch (_: Exception) {
                null
            }
        }

        fun parseApkmInfo(jsonText: String?): ApkmMeta? {
            if (jsonText.isNullOrBlank()) return null
            return try {
                val obj = JSONObject(jsonText)
                val pkg = obj.optString("pname", "")
                val minSdk = obj.optString("minapi", "1").toIntOrNull() ?: 1
                ApkmMeta(pkg, minSdk)
            } catch (_: Exception) {
                null
            }
        }

        fun sanitizeApkEntryName(entryName: String, index: Int): String {
            val base = entryName.substringAfterLast('/').substringAfterLast('\\')
            val clean = base.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return if (clean.isBlank()) "split_$index.apk" else clean
        }

        fun isBaseApkByFileName(fileName: String, knownPkgName: String = ""): Boolean {
            val lower = fileName.lowercase(Locale.US)
            if (lower == "base.apk" || lower == "base-master.apk") return true
            if (knownPkgName.isNotBlank() && lower == "${knownPkgName.lowercase(Locale.US)}.apk") return true
            if (lower.startsWith("config.") || lower.contains("split_config") || lower.startsWith("split.")) {
                return false
            }
            if (detectAbiTag(lower) != null || detectDpiTag(lower) != null) {
                return false
            }
            return true
        }

        fun detectAbiTag(name: String): String? {
            val normalized = name.lowercase(Locale.US).replace("-", "_")
            return ABI_ORDER.firstOrNull { normalized.contains(it) }
        }

        fun detectDpiTag(name: String): String? {
            val normalized = name.lowercase(Locale.US)
            if (Regex("(^|[._-])nodpi([._-]|\\.apk|$)").containsMatchIn(normalized)) return "nodpi"
            if (Regex("(^|[._-])anydpi([._-]|\\.apk|$)").containsMatchIn(normalized)) return "anydpi"
            return DPI_BUCKETS.keys
                .sortedByDescending { it.length }
                .firstOrNull { bucket ->
                    Regex("(^|[._-])$bucket([._-]|\\.apk|$)").containsMatchIn(normalized)
                }
        }

        fun selectSplitsForDevice(
            units: List<ParsedApkUnit>,
            baseUnit: ParsedApkUnit,
            supportedAbis: List<String>,
            deviceDpi: Int
        ): SplitSelectionResult {
            val rawSplits = units.filter { it.file != baseUnit.file }
            if (rawSplits.isEmpty()) {
                return SplitSelectionResult(listOf(baseUnit.file), hasRequiredSplits = false)
            }

            val cpuSplits = rawSplits.filter { it.abiTag != null }
            val dpiSplits = rawSplits.filter { it.dpiTag != null && it.abiTag == null }
            val otherSplits = rawSplits.filter { it.abiTag == null && it.dpiTag == null }

            val normalizedSupported = supportedAbis.map { it.lowercase(Locale.US).replace("-", "_") }
            val keptCpu: List<ParsedApkUnit> = if (cpuSplits.isNotEmpty()) {
                var matched: ParsedApkUnit? = null
                for (abi in normalizedSupported) {
                    matched = cpuSplits.firstOrNull { it.abiTag == abi }
                    if (matched != null) break
                }
                if (matched == null) {
                    val foundAbis = cpuSplits.mapNotNull { it.abiTag }.distinct().joinToString(", ")
                    return SplitSelectionResult(
                        selectedApks = emptyList(),
                        hasRequiredSplits = true,
                        error = "Bundle incompatible: requiere ABI [$foundAbis] y este dispositivo soporta [${normalizedSupported.joinToString(", ")}]."
                    )
                }
                listOf(matched)
            } else {
                emptyList()
            }

            val keptDpi: List<ParsedApkUnit> = if (dpiSplits.isNotEmpty()) {
                val universalDpi = dpiSplits.filter { it.dpiTag == "nodpi" || it.dpiTag == "anydpi" }
                val bucketSplits = dpiSplits.filter { it.dpiTag in DPI_BUCKETS }
                val bestBucket = bucketSplits.minByOrNull { split ->
                    val dpiVal = DPI_BUCKETS[split.dpiTag] ?: 320
                    abs(dpiVal - deviceDpi)
                }
                val chosen = mutableListOf<ParsedApkUnit>()
                chosen.addAll(universalDpi)
                if (bestBucket != null) chosen.add(bestBucket)
                if (chosen.isEmpty()) listOf(dpiSplits.first()) else chosen
            } else {
                emptyList()
            }

            val selected = listOf(baseUnit.file) +
                keptCpu.map { it.file } +
                keptDpi.map { it.file } +
                otherSplits.map { it.file }

            return SplitSelectionResult(
                selectedApks = selected.distinct(),
                hasRequiredSplits = keptCpu.isNotEmpty() || keptDpi.isNotEmpty()
            )
        }
    }
}
