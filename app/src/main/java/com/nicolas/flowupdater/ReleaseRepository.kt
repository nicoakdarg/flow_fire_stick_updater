package com.nicolas.flowupdater

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.jsoup.Jsoup
import java.util.Locale

class ReleaseRepository(
    private val client: OkHttpClient,
    private val userAgent: String
) {

    fun fetchFromOpenCatalog(candidates: List<String>): List<FlowRelease> {
        val list = mutableListOf<FlowRelease>()
        for (pkg in candidates) {
            try {
                val apiUrl = "https://ws75.aptoide.com/api/7/app/getMeta?package_name=$pkg"
                val req = Request.Builder()
                    .url(apiUrl)
                    .header("User-Agent", userAgent)
                    .header("Accept", "application/json")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use
                    val bodyStr = resp.body?.string() ?: return@use
                    val json = JSONObject(bodyStr)
                    val data = json.optJSONObject("data") ?: return@use
                    val appId = data.optLong("id", -1L)

                    val latestFile = data.optJSONObject("file")
                    if (latestFile != null) {
                        addAptoideFile(
                            target = list,
                            fileObj = latestFile,
                            rawDate = data.optString("updated").ifEmpty { data.optString("added") }
                        )
                    }

                    if (appId > 0 && list.size < 10) {
                        val histUrl = "https://ws75.aptoide.com/api/7/app/getVersions?app_id=$appId&limit=10"
                        val histReq = Request.Builder()
                            .url(histUrl)
                            .header("User-Agent", userAgent)
                            .header("Accept", "application/json")
                            .build()
                        client.newCall(histReq).execute().use histCall@{ hResp ->
                            if (!hResp.isSuccessful) return@histCall
                            val hStr = hResp.body?.string() ?: return@histCall
                            val hJson = JSONObject(hStr)
                            val nodes = hJson.optJSONObject("datalist")?.optJSONArray("list")
                            if (nodes != null) {
                                for (i in 0 until nodes.length()) {
                                    val node = nodes.getJSONObject(i)
                                    val f = node.optJSONObject("file") ?: continue
                                    val rawDate = node.optString("updated").ifEmpty { node.optString("added") }
                                    addAptoideFile(list, f, rawDate)
                                    if (list.size >= 10) break
                                }
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Skip failing candidate package and continue probing others
            }
            if (list.size >= 10) return list
        }
        return list
    }

    private fun addAptoideFile(target: MutableList<FlowRelease>, fileObj: JSONObject, rawDate: String) {
        val verName = extractNumericVersion(fileObj.optString("vername"))
        val apkPath = fileObj.optString("path").ifEmpty { fileObj.optString("path_alt") }
        val fileSize = fileObj.optLong("filesize", -1L)
        val sha1 = fileObj.optString("sha1", "")
        val (dateLabel, dateKey) = parseReleaseDate(rawDate)
        if (verName.isNotEmpty() && apkPath.isNotEmpty() && target.none { it.versionName == "v$verName" }) {
            target.add(
                FlowRelease(
                    versionName = "v$verName",
                    releaseDate = dateLabel,
                    dateSortKey = dateKey,
                    source = "Catálogo TV",
                    targetUrl = apkPath,
                    isDirectDownload = true,
                    expectedSizeBytes = fileSize,
                    expectedSha1 = sha1
                )
            )
        }
    }

    fun tryFetchHtmlWithOkHttp(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "es-AR,es;q=0.9,en-US;q=0.8,en;q=0.7")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val html = resp.body?.string() ?: return null
                if (looksLikeBotChallenge(html)) return null
                html
            }
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private val MONTH_MAP = mapOf(
            "jan" to 1L, "ene" to 1L, "january" to 1L, "enero" to 1L,
            "feb" to 2L, "february" to 2L, "febrero" to 2L,
            "mar" to 3L, "march" to 3L, "marzo" to 3L,
            "apr" to 4L, "abr" to 4L, "april" to 4L, "abril" to 4L,
            "may" to 5L, "mayo" to 5L,
            "jun" to 6L, "june" to 6L, "junio" to 6L,
            "jul" to 7L, "july" to 7L, "julio" to 7L,
            "aug" to 8L, "ago" to 8L, "august" to 8L, "agosto" to 8L,
            "sep" to 9L, "sept" to 9L, "set" to 9L, "september" to 9L, "septiembre" to 9L,
            "oct" to 10L, "october" to 10L, "octubre" to 10L,
            "nov" to 11L, "november" to 11L, "noviembre" to 11L,
            "dec" to 12L, "dic" to 12L, "december" to 12L, "diciembre" to 12L
        )

        fun looksLikeBotChallenge(html: String): Boolean {
            if (html.length < 400) return true
            val lower = html.lowercase(Locale.US)
            return lower.contains("cf-browser-verification") ||
                lower.contains("just a moment...") ||
                lower.contains("challenge-platform") ||
                lower.contains("enable javascript and cookies to continue")
        }

        fun extractNumericVersion(text: String): String =
            Regex("""\d+(?:\.\d+)+""").find(text)?.value ?: ""

        fun versionSortKey(versionStr: String): Long {
            val parts = extractNumericVersion(versionStr).split(".").mapNotNull { it.toLongOrNull() }
            var score = 0L
            for (i in 0 until 4) {
                score = score * 10000L + parts.getOrElse(i) { 0L }
            }
            return score
        }

        fun parseReleaseDate(rawDate: String): Pair<String, Long> {
            val clean = rawDate.trim()
            if (clean.isEmpty()) return Pair("Fecha s/d", 0L)

            Regex("""(\d{4})-(\d{1,2})-(\d{1,2})""").find(clean)?.let { m ->
                val y = m.groupValues[1].toLong()
                val mo = m.groupValues[2].toLong()
                val d = m.groupValues[3].toLong()
                if (mo in 1..12 && d in 1..31) {
                    return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
                }
            }

            Regex("""([A-Za-zñÑ]{3,10})\.?\s+(\d{1,2}),?\s+(\d{4})""").find(clean)?.let { m ->
                val mo = MONTH_MAP[m.groupValues[1].lowercase(Locale.US)]
                val d = m.groupValues[2].toLongOrNull()
                val y = m.groupValues[3].toLongOrNull()
                if (mo != null && d != null && y != null && d in 1..31) {
                    return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
                }
            }

            Regex("""(\d{1,2})\s+(?:de\s+)?([A-Za-zñÑ]{3,10})\.?\s+(?:de\s+)?(\d{4})""").find(clean)?.let { m ->
                val d = m.groupValues[1].toLongOrNull()
                val mo = MONTH_MAP[m.groupValues[2].lowercase(Locale.US)]
                val y = m.groupValues[3].toLongOrNull()
                if (mo != null && d != null && y != null && d in 1..31) {
                    return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
                }
            }

            Regex("""(\d{1,2})/(\d{1,2})/(\d{4})""").find(clean)?.let { m ->
                val first = m.groupValues[1].toLong()
                val second = m.groupValues[2].toLong()
                val y = m.groupValues[3].toLong()
                val (d, mo) = when {
                    first > 12 && second in 1..12 -> first to second
                    second > 12 && first in 1..12 -> second to first
                    else -> first to second
                }
                if (mo in 1..12 && d in 1..31) {
                    return Pair(String.format(Locale.US, "%04d-%02d-%02d", y, mo, d), y * 10000L + mo * 100L + d)
                }
            }

            return Pair("Fecha s/d", 0L)
        }

        fun parseApkPureHtml(html: String, baseUrl: String = "https://apkpure.com", maxItems: Int = 6): List<FlowRelease> {
            val parsed = mutableListOf<FlowRelease>()
            val doc = Jsoup.parse(html, baseUrl)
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

                if (cleanVer.isNotEmpty() && href.isNotEmpty() &&
                    parsed.none { extractNumericVersion(it.versionName) == cleanVer }
                ) {
                    parsed.add(
                        FlowRelease(
                            versionName = "v$cleanVer",
                            releaseDate = dateLabel,
                            dateSortKey = dateKey,
                            source = "APKPure",
                            targetUrl = href,
                            isDirectDownload = false
                        )
                    )
                }
                if (parsed.size >= maxItems) break
            }
            return parsed
        }

        fun parseApkMirrorHtml(html: String, baseUrl: String = "https://www.apkmirror.com", maxItems: Int = 6): List<FlowRelease> {
            val parsed = mutableListOf<FlowRelease>()
            val doc = Jsoup.parse(html, baseUrl)
            val rows = doc.select("div.appRow")
            for (row in rows) {
                val linkEl = row.selectFirst("a.fontBlack, h5.appRowTitle a") ?: continue
                val cleanVer = extractNumericVersion(linkEl.text().trim())
                val href = linkEl.absUrl("href")
                val dateEl = row.selectFirst("span.dateyear_utc")
                val rawDate = dateEl?.attr("data-utcdate")?.ifEmpty { dateEl.text() } ?: row.text()
                val (dateLabel, dateKey) = parseReleaseDate(rawDate)

                if (cleanVer.isNotEmpty() && href.contains("flow", ignoreCase = true) &&
                    parsed.none { extractNumericVersion(it.versionName) == cleanVer }
                ) {
                    parsed.add(
                        FlowRelease(
                            versionName = "v$cleanVer",
                            releaseDate = dateLabel,
                            dateSortKey = dateKey,
                            source = "APKMirror",
                            targetUrl = href,
                            isDirectDownload = false
                        )
                    )
                }
                if (parsed.size >= maxItems) break
            }
            return parsed
        }

        fun mergeAndSortReleases(releases: List<FlowRelease>, limit: Int = 10): List<FlowRelease> {
            return releases
                .sortedWith(
                    compareByDescending<FlowRelease> { it.dateSortKey }
                        .thenByDescending { versionSortKey(it.versionName) }
                        .thenByDescending { if (it.isDirectDownload) 1 else 0 }
                )
                .take(limit)
        }
    }
}
