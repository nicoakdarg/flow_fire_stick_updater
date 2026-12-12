package com.nicolas.flowupdater

import java.io.File

data class FlowRelease(
    val versionName: String,
    val releaseDate: String,
    val dateSortKey: Long,
    val source: String,
    val targetUrl: String,
    val isDirectDownload: Boolean = false,
    val expectedSizeBytes: Long = -1L,
    val expectedSha1: String = ""
)

data class CapturedDownload(
    val url: String,
    val userAgent: String,
    val cookies: String,
    val referer: String,
    val mimeType: String = "",
    val contentDisposition: String = "",
    val expectedSizeBytes: Long = -1L
)

data class DownloadAttemptResult(
    val file: File?,
    val diagnostic: String,
    val method: String = ""
)

data class ParsedApkUnit(
    val file: File,
    val packageName: String,
    val isBaseApk: Boolean,
    val minSdk: Int,
    val splitName: String = "",
    val abiTag: String? = null,
    val dpiTag: String? = null
)

data class BundlePlan(
    val packageName: String,
    val baseApk: File,
    val allApksToInstall: List<File>,
    val hasRequiredSplits: Boolean,
    val isStandaloneApk: Boolean
)
