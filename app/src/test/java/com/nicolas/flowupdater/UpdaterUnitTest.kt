package com.nicolas.flowupdater

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class UpdaterUnitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parseReleaseDate_handlesIsoEnglishSpanishAndSlashFormats() {
        assertEquals("2025-11-18" to 20251118L, ReleaseRepository.parseReleaseDate("2025-11-18T14:22:00"))
        assertEquals("2025-10-04" to 20251004L, ReleaseRepository.parseReleaseDate("Oct 4, 2025"))
        assertEquals("2025-12-25" to 20251225L, ReleaseRepository.parseReleaseDate("12/25/2025"))
        assertEquals("2025-05-19" to 20250519L, ReleaseRepository.parseReleaseDate("19 de mayo de 2025"))
        assertEquals("Fecha s/d" to 0L, ReleaseRepository.parseReleaseDate(""))
    }

    @Test
    fun parseApkPureHtml_extractsVersionsAndDates() {
        val html = """
            <html><body>
              <ul class="ver-wrap">
                <li>
                  <a class="ver_download_link" data-dt-version="3.94.0" href="/es/flow-android-tv/ar.com.flow.androidtv/download/3.94.0">
                    <span class="ver-item-n">v3.94.0</span>
                    <span class="ver-item-t">2025-11-01</span>
                  </a>
                </li>
              </ul>
            </body></html>
        """.trimIndent()

        val list = ReleaseRepository.parseApkPureHtml(html)
        assertEquals(1, list.size)
        assertEquals("v3.94.0", list[0].versionName)
        assertEquals("2025-11-01", list[0].releaseDate)
        assertEquals("APKPure", list[0].source)
        assertTrue(list[0].targetUrl.startsWith("https://apkpure.com/"))
    }

    @Test
    fun parseApkMirrorHtml_extractsFlowRowsOnly() {
        val html = """
            <html><body>
              <div class="appRow">
                <h5 class="appRowTitle"><a class="fontBlack" href="/apk/telecom-argentina-s-a/flow-android-tv/flow-3-95-0-release/">Flow 3.95.0</a></h5>
                <span class="dateyear_utc" data-utcdate="2025-12-01">Dec 1, 2025</span>
              </div>
              <div class="appRow">
                <h5 class="appRowTitle"><a class="fontBlack" href="/apk/other/unrelated/">Other 1.0</a></h5>
              </div>
            </body></html>
        """.trimIndent()

        val list = ReleaseRepository.parseApkMirrorHtml(html)
        assertEquals(1, list.size)
        assertEquals("v3.95.0", list[0].versionName)
        assertEquals("2025-12-01", list[0].releaseDate)
        assertEquals("APKMirror", list[0].source)
    }

    @Test
    fun validateZipPackage_detectsHtmlAndTruncatedZipAndValidZip() {
        val htmlFile = tempFolder.newFile("blocked.pkg").apply {
            writeText("<!DOCTYPE html><html><body>Just a moment...</body></html>")
        }
        val htmlErr = DownloadEngine.validateZipPackage(htmlFile)
        assertNotNull(htmlErr)
        assertTrue(htmlErr!!.contains("HTML", ignoreCase = true))

        val validZip = tempFolder.newFile("valid.apk")
        ZipOutputStream(FileOutputStream(validZip)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("manifest-bytes-here".toByteArray())
            zos.closeEntry()
        }
        assertNull(DownloadEngine.validateZipPackage(validZip))

        // Truncate last 10 bytes to simulate cut download
        val truncatedZip = tempFolder.newFile("truncated.apk")
        val allBytes = validZip.readBytes()
        truncatedZip.writeBytes(allBytes.copyOfRange(0, allBytes.size - 10))
        val truncErr = DownloadEngine.validateZipPackage(truncatedZip)
        assertNotNull(truncErr)
    }

    @Test
    fun selectSplitsForDevice_picksPriorityAbiAndClosestDpiAndRejectsIncompatible() {
        val dir = tempFolder.newFolder("splits")
        val base = File(dir, "base.apk").apply { writeText("b") }
        val arm64 = File(dir, "config.arm64_v8a.apk").apply { writeText("a64") }
        val armv7 = File(dir, "config.armeabi_v7a.apk").apply { writeText("a32") }
        val x86 = File(dir, "config.x86.apk").apply { writeText("x86") }
        val tvdpi = File(dir, "config.tvdpi.apk").apply { writeText("tv") }
        val xxhdpi = File(dir, "config.xxhdpi.apk").apply { writeText("xxh") }
        val esLang = File(dir, "config.es.apk").apply { writeText("es") }

        val units = listOf(
            ParsedApkUnit(base, "ar.com.flow.androidtv", true, 24, "base"),
            ParsedApkUnit(arm64, "ar.com.flow.androidtv", false, 24, "config.arm64_v8a", abiTag = "arm64_v8a"),
            ParsedApkUnit(armv7, "ar.com.flow.androidtv", false, 24, "config.armeabi_v7a", abiTag = "armeabi_v7a"),
            ParsedApkUnit(x86, "ar.com.flow.androidtv", false, 24, "config.x86", abiTag = "x86"),
            ParsedApkUnit(tvdpi, "ar.com.flow.androidtv", false, 24, "config.tvdpi", dpiTag = "tvdpi"),
            ParsedApkUnit(xxhdpi, "ar.com.flow.androidtv", false, 24, "config.xxhdpi", dpiTag = "xxhdpi"),
            ParsedApkUnit(esLang, "ar.com.flow.androidtv", false, 24, "config.es")
        )

        val baseUnit = units.first()
        val result = ApkInstallerEngine.selectSplitsForDevice(
            units = units,
            baseUnit = baseUnit,
            supportedAbis = listOf("armeabi-v7a", "armeabi"),
            deviceDpi = 213
        )
        assertNull(result.error)
        assertTrue(result.hasRequiredSplits)
        assertTrue(result.selectedApks.contains(base))
        assertTrue(result.selectedApks.contains(armv7))
        assertFalse(result.selectedApks.contains(arm64))
        assertFalse(result.selectedApks.contains(x86))
        assertTrue(result.selectedApks.contains(tvdpi))
        assertFalse(result.selectedApks.contains(xxhdpi))
        assertTrue(result.selectedApks.contains(esLang))

        // Incompatible device (only x86 split available on ARM Fire TV)
        val x86OnlyUnits = listOf(
            units[0],
            units[3]
        )
        val incompatible = ApkInstallerEngine.selectSplitsForDevice(
            units = x86OnlyUnits,
            baseUnit = baseUnit,
            supportedAbis = listOf("arm64-v8a", "armeabi-v7a"),
            deviceDpi = 320
        )
        assertNotNull(incompatible.error)
    }

    @Test
    fun parseXapkManifest_mapsBaseAndSplitsCorrectly() {
        val json = """
            {
              "package_name": "ar.com.flow.androidtv",
              "min_sdk_version": "24",
              "split_apks": [
                {"file": "ar.com.flow.androidtv.apk", "id": "base"},
                {"file": "config.armeabi_v7a.apk", "id": "config.armeabi_v7a"}
              ]
            }
        """.trimIndent()
        val meta = ApkInstallerEngine.parseXapkManifest(json)
        assertNotNull(meta)
        assertEquals("ar.com.flow.androidtv", meta!!.packageName)
        assertEquals(24, meta.minSdk)
        assertEquals("base", meta.splitIdByFileName["ar.com.flow.androidtv.apk"])
        assertEquals("config.armeabi_v7a", meta.splitIdByFileName["config.armeabi_v7a.apk"])
    }
}
