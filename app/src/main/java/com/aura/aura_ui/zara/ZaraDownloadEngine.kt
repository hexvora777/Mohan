package com.aura.aura_ui.zara

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.FileProvider
import com.aura.aura_ui.agentcore.PublicDns
import com.aura.aura_ui.agentcore.SecretPatterns
import com.aura.aura_ui.mcp.bridge.AppWebSearchBridge
import com.aura.aura_ui.mcp.bridge.TavilyKeyStore
import com.aura.aura_ui.services.startActivityAsAura
import com.aura.mcp.bridge.WebSearchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

enum class DownloadTaskState {
    CREATED,
    QUEUED,
    DOWNLOADING,
    VERIFYING,
    COMPLETED,
    PAUSED,
    FAILED,
    CANCELLED,
    INTERRUPTED,
    PERMISSION_REQUIRED,
    AUTHENTICATION_REQUIRED,
    UNKNOWN_RESULT,
}

enum class DownloadMethod {
    DIRECT_DOWNLOAD_MANAGER,
    MEDIA_STORE_DOWNLOAD,
    SAF_PICKER,
    BROWSER_HANDOFF,
    ACCESSIBILITY_FALLBACK,
}

@Serializable
data class DownloadTask(
    val taskId: String,
    val originalRequest: String,
    val sourceUrl: String,
    val finalUrl: String = sourceUrl,
    val filename: String,
    val mimeType: String = "application/octet-stream",
    val destinationUri: String? = null,
    val localFilePath: String? = null,
    val downloadId: Long = -1L,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val state: DownloadTaskState = DownloadTaskState.CREATED,
    val method: DownloadMethod = DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
    val errorDetails: String? = null,
    val verificationResult: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val completedAtMs: Long? = null,
)

data class DiscoveredDownloadLink(
    val url: String,
    val title: String,
    val sourcePage: String,
    val extension: String,
    val score: Int,
    val isTrustedOfficial: Boolean,
)

data class LinkInspectionResult(
    val ok: Boolean,
    val originalUrl: String,
    val finalUrl: String,
    val httpStatus: Int,
    val mimeType: String,
    val contentLength: Long,
    val suggestedFilename: String,
    val isDirectDownloadable: Boolean,
    val requiresAuthOrLogin: Boolean = false,
    val requiresCaptchaOrHuman: Boolean = false,
    val embeddedDownloadLinks: List<DiscoveredDownloadLink> = emptyList(),
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

data class DownloadVerificationOutcome(
    val verified: Boolean,
    val reason: String,
    val detectedMime: String? = null,
)

/**
 * Pure-JVM helpers for method selection, link extraction, header verification, and filename safety.
 */
object ZaraDownloadLogic {

    private val OFFICIAL_OR_EDU_HOSTS = listOf(
        ".gov.in", ".nic.in", ".ac.in", "nta.ac.in", "ncert.nic.in", "cbse.gov.in",
        ".edu", "archive.org", "github.com",
    )
    private val KNOWN_EDU_EXAM_HOSTS = listOf(
        "embibe.com", "allen.ac.in", "aakash.ac.in", "vedantu.com", "byjus.com",
        "careers360.com", "jagranjosh.com", "shiksha.com", "selfstudys.com",
    )
    private val DIRECT_EXTENSIONS = setOf(
        "pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "csv", "txt",
        "zip", "rar", "7z", "png", "jpg", "jpeg", "webp", "mp4", "mp3", "m4a", "apk", "epub",
    )
    private val DIRECT_MIME_PREFIXES = listOf(
        "application/pdf", "application/zip", "application/x-zip", "application/msword",
        "application/vnd.openxmlformats", "application/vnd.ms-", "application/octet-stream",
        "application/epub+zip", "image/", "video/", "audio/", "text/csv",
    )
    private val HREF_REGEX = Regex("""(?is)<a\s+[^>]*href\s*=\s*["']([^"']+)["'][^>]*>(.*?)</a>""")
    private val TAG_STRIP = Regex("""<[^>]+>""")
    private val LOGIN_PATH_HINTS = listOf("/login", "/signin", "/sign-in", "/auth", "accounts.google.com", "oauth")
    private val CAPTCHA_HTML_HINTS = listOf("cf-chl", "cf_chl", "g-recaptcha", "hcaptcha", "turnstile", "verify you are human")

    fun selectDownloadMethod(
        url: String,
        mimeType: String?,
        userChoseCustomFolder: Boolean = false,
        requiresLoginOrCaptcha: Boolean = false,
        requiresUiFallback: Boolean = false,
    ): DownloadMethod {
        if (userChoseCustomFolder) return DownloadMethod.SAF_PICKER
        if (requiresUiFallback) return DownloadMethod.ACCESSIBILITY_FALLBACK
        if (requiresLoginOrCaptcha) return DownloadMethod.BROWSER_HANDOFF
        val lowerUrl = url.lowercase(Locale.ROOT)
        val lowerMime = mimeType.orEmpty().lowercase(Locale.ROOT)
        if ((lowerMime.startsWith("image/") || lowerMime.startsWith("video/") || lowerMime.startsWith("audio/")) &&
            !lowerUrl.startsWith("http")
        ) {
            return DownloadMethod.MEDIA_STORE_DOWNLOAD
        }
        return DownloadMethod.DIRECT_DOWNLOAD_MANAGER
    }

    fun sanitizeFilename(rawName: String?, fallbackUrl: String?, mimeType: String?): String {
        val raw = rawName?.trim()?.takeIf { it.isNotBlank() }
            ?: runCatching { fallbackUrl?.toHttpUrlOrNull()?.pathSegments?.lastOrNull { it.isNotBlank() } }.getOrNull()
            ?: "download"
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]+"), "_")
            .trim('.', ' ', '_')
            .take(120)
            .ifBlank { "download" }
        if ('.' in cleaned.substringAfterLast('/', cleaned)) return cleaned
        val ext = when {
            mimeType?.contains("pdf", ignoreCase = true) == true -> "pdf"
            mimeType?.contains("png", ignoreCase = true) == true -> "png"
            mimeType?.contains("jpeg", ignoreCase = true) == true || mimeType?.contains("jpg", ignoreCase = true) == true -> "jpg"
            mimeType?.contains("mp4", ignoreCase = true) == true -> "mp4"
            mimeType?.contains("zip", ignoreCase = true) == true -> "zip"
            mimeType?.contains("wordprocessingml", ignoreCase = true) == true -> "docx"
            mimeType?.contains("spreadsheetml", ignoreCase = true) == true -> "xlsx"
            else -> null
        }
        return if (ext != null) "$cleaned.$ext" else cleaned
    }

    fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val starMatch = Regex("""(?i)filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;]+)""").find(header)
        if (starMatch != null) {
            val decoded = runCatching { URLDecoder.decode(starMatch.groupValues[1].trim().trim('"'), "UTF-8") }.getOrNull()
            if (!decoded.isNullOrBlank()) return decoded
        }
        val plainMatch = Regex("""(?i)filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\s]+)""").find(header)
        return plainMatch?.let { m -> (m.groupValues[1].ifBlank { m.groupValues[2] }).trim() }?.takeIf { it.isNotBlank() }
    }

    fun extensionOf(urlOrName: String): String {
        val noQuery = urlOrName.substringBefore('?').substringBefore('#')
        val last = noQuery.substringAfterLast('/')
        return if ('.' in last) last.substringAfterLast('.').lowercase(Locale.ROOT) else ""
    }

    fun isDirectBinaryMime(mimeType: String?): Boolean {
        val m = mimeType.orEmpty().lowercase(Locale.ROOT).substringBefore(';').trim()
        if (m.isBlank()) return false
        return DIRECT_MIME_PREFIXES.any { m == it || m.startsWith(it) }
    }

    fun looksLikeAuthOrLogin(httpStatus: Int, finalUrl: String, htmlSnippet: String): Boolean {
        if (httpStatus == 401 || httpStatus == 403) return true
        val lowerUrl = finalUrl.lowercase(Locale.ROOT)
        if (LOGIN_PATH_HINTS.any { lowerUrl.contains(it) }) return true
        val lowerHtml = htmlSnippet.take(4096).lowercase(Locale.ROOT)
        return lowerHtml.contains("type=\"password\"") ||
            (lowerHtml.contains("sign in") && lowerHtml.contains("password"))
    }

    fun looksLikeCaptchaOrChallenge(htmlSnippet: String): Boolean {
        val lowerHtml = htmlSnippet.take(8192).lowercase(Locale.ROOT)
        return CAPTCHA_HTML_HINTS.any { lowerHtml.contains(it) }
    }

    fun extractDownloadLinks(baseUrl: String, html: String, queryHint: String = ""): List<DiscoveredDownloadLink> {
        val base = baseUrl.toHttpUrlOrNull() ?: return emptyList()
        val queryTokens = queryHint.lowercase(Locale.ROOT).split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }
        val seen = LinkedHashMap<String, DiscoveredDownloadLink>()
        for (m in HREF_REGEX.findAll(html)) {
            val rawHref = m.groupValues[1].trim()
            if (rawHref.isBlank() || rawHref.startsWith("#") ||
                rawHref.startsWith("javascript:", ignoreCase = true) ||
                rawHref.startsWith("mailto:", ignoreCase = true)
            ) {
                continue
            }
            val resolved = base.resolve(rawHref) ?: continue
            val resolvedStr = resolved.toString()
            if (!PublicDns.isHostLiteralAllowedOrDomain(resolved.host)) continue
            val ext = extensionOf(resolvedStr)
            val anchorText = TAG_STRIP.replace(m.groupValues[2], " ").replace(Regex("\\s+"), " ").trim().take(120)
            val combined = "$resolvedStr $anchorText".lowercase(Locale.ROOT)
            val looksDownloadable = ext in DIRECT_EXTENSIONS ||
                combined.contains("download") ||
                combined.contains(".pdf") ||
                combined.contains("question paper")
            if (!looksDownloadable) continue

            val hostLower = resolved.host.lowercase(Locale.ROOT)
            val isOfficial = OFFICIAL_OR_EDU_HOSTS.any { hostLower.endsWith(it) || hostLower == it.trimStart('.') }
            val isTrustedEdu = KNOWN_EDU_EXAM_HOSTS.any { hostLower.endsWith(it) }
            var score = 0
            if (ext == "pdf") score += 25 else if (ext in DIRECT_EXTENSIONS) score += 15
            if (isOfficial) score += 20 else if (isTrustedEdu) score += 10
            if (combined.contains("download")) score += 5
            for (tok in queryTokens) {
                if (combined.contains(tok)) score += 6
            }
            val link = DiscoveredDownloadLink(
                url = resolvedStr,
                title = anchorText.ifBlank { sanitizeFilename(null, resolvedStr, null) },
                sourcePage = baseUrl,
                extension = ext,
                score = score,
                isTrustedOfficial = isOfficial || isTrustedEdu,
            )
            val prev = seen[resolvedStr]
            if (prev == null || link.score > prev.score) seen[resolvedStr] = link
        }
        return seen.values.sortedByDescending { it.score }.take(25)
    }

    fun verifyDownloadedContent(
        expectedMime: String?,
        filename: String,
        fileSizeBytes: Long,
        headerBytes: ByteArray,
    ): DownloadVerificationOutcome {
        if (fileSizeBytes <= 0L) {
            return DownloadVerificationOutcome(false, "Downloaded file is empty (0 bytes).")
        }
        val asciiHead = String(headerBytes.take(512).toByteArray(), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        val lowerHead = asciiHead.lowercase(Locale.ROOT)
        val ext = extensionOf(filename)
        val expectPdf = ext == "pdf" || expectedMime?.contains("pdf", ignoreCase = true) == true
        if (expectPdf) {
            if (asciiHead.startsWith("%PDF-")) {
                return DownloadVerificationOutcome(true, "verified_pdf_magic_and_size", "application/pdf")
            }
            if (lowerHead.startsWith("<!doctype") || lowerHead.startsWith("<html")) {
                return DownloadVerificationOutcome(
                    false,
                    "Website returned an HTML webpage (login, redirect, or block) instead of a PDF file.",
                    "text/html",
                )
            }
            if (headerBytes.isNotEmpty()) {
                return DownloadVerificationOutcome(
                    false,
                    "Downloaded file does not have a valid %PDF header.",
                )
            }
        }
        if (ext == "png" && headerBytes.size >= 4) {
            val isPng = headerBytes[0] == 0x89.toByte() && headerBytes[1] == 'P'.code.toByte() &&
                headerBytes[2] == 'N'.code.toByte() && headerBytes[3] == 'G'.code.toByte()
            if (!isPng && lowerHead.startsWith("<html")) {
                return DownloadVerificationOutcome(false, "Website returned HTML instead of a PNG image.", "text/html")
            }
        }
        if ((ext == "jpg" || ext == "jpeg") && headerBytes.size >= 2) {
            val isJpg = headerBytes[0] == 0xFF.toByte() && headerBytes[1] == 0xD8.toByte()
            if (!isJpg && lowerHead.startsWith("<html")) {
                return DownloadVerificationOutcome(false, "Website returned HTML instead of a JPEG image.", "text/html")
            }
        }
        if (ext in setOf("zip", "docx", "xlsx", "pptx") && headerBytes.size >= 2) {
            val isZip = headerBytes[0] == 'P'.code.toByte() && headerBytes[1] == 'K'.code.toByte()
            if (!isZip && lowerHead.startsWith("<html")) {
                return DownloadVerificationOutcome(false, "Website returned HTML instead of a valid archive/document.", "text/html")
            }
        }
        return DownloadVerificationOutcome(true, "verified_size_and_format", expectedMime)
    }
}

private fun PublicDns.isHostLiteralAllowedOrDomain(host: String): Boolean {
    val h = host.lowercase(Locale.ROOT)
    if (h == "localhost" || h.endsWith(".local") || h.endsWith(".internal")) return false
    val ipv4 = Regex("""^\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}$""")
    if (ipv4.matches(h)) {
        return runCatching { java.net.InetAddress.getByName(h) }.getOrNull()?.let { PublicDns.isPublic(it) } == true
    }
    return true
}

/**
 * Web search + direct downloadable file discovery using Tavily (when configured) and public
 * HTML search fallback (`PublicDns`-hardened) plus direct link inspection.
 */
object WebDownloadDiscovery {

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(PublicDns)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(25, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private const val UA =
        "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"

    suspend fun searchDownloadSources(
        context: Context,
        query: String,
        fileType: String? = "pdf",
    ): List<DiscoveredDownloadLink> = withContext(Dispatchers.IO) {
        val cleanQuery = SecretPatterns.redact(query).trim()
        if (cleanQuery.isBlank()) return@withContext emptyList()
        val extFilter = fileType?.trim()?.lowercase(Locale.ROOT)?.trimStart('.').orEmpty()
        val searchQuery = if (extFilter.isNotBlank() && extFilter != "any" && !cleanQuery.lowercase(Locale.ROOT).contains(extFilter)) {
            "$cleanQuery $extFilter"
        } else {
            cleanQuery
        }

        val pageCandidates = LinkedHashSet<String>()
        val directCandidates = LinkedHashMap<String, DiscoveredDownloadLink>()

        fun considerCandidateUrl(url: String, title: String, pageSrc: String, bonus: Int = 0) {
            val parsed = url.toHttpUrlOrNull() ?: return
            if (!PublicDns.isHostLiteralAllowedOrDomain(parsed.host)) return
            val ext = ZaraDownloadLogic.extensionOf(url)
            if (ext in setOf("pdf", "doc", "docx", "xls", "xlsx", "zip", "png", "jpg", "jpeg", "mp4")) {
                val official = listOf(".gov.in", ".nic.in", ".ac.in", ".edu").any { parsed.host.lowercase().endsWith(it) }
                val score = 30 + bonus + if (ext == extFilter) 20 else 0 + if (official) 15 else 0
                val entry = DiscoveredDownloadLink(url, title.ifBlank { url }, pageSrc, ext, score, official)
                val prev = directCandidates[url]
                if (prev == null || entry.score > prev.score) directCandidates[url] = entry
            } else {
                pageCandidates += url
            }
        }

        // 1. Official Tavily search if configured
        val tavily = AppWebSearchBridge(TavilyKeyStore(context))
        if (tavily.isConfigured()) {
            when (val res = tavily.search(searchQuery, maxResults = 6, topic = "general")) {
                is WebSearchResult.Success -> {
                    res.results.forEach { r -> considerCandidateUrl(r.url, r.title, "tavily", bonus = 10) }
                }
                else -> Unit
            }
        }

        // 2. Public DuckDuckGo HTML discovery (no API key needed; PublicDns enforced)
        if (directCandidates.size < 3 && pageCandidates.size < 4) {
            val encoded = URLEncoder.encode(searchQuery, "UTF-8")
            fetchHtml("https://html.duckduckgo.com/html/?q=$encoded")?.let { html ->
                extractDuckDuckGoLinks(html).forEach { (url, title) ->
                    considerCandidateUrl(url, title, "duckduckgo_html")
                }
            }
        }

        // 3. Inspect top 3 candidate educational/official pages for embedded PDF links
        for (pageUrl in pageCandidates.take(3)) {
            if (directCandidates.size >= 8) break
            fetchHtml(pageUrl)?.let { pageHtml ->
                ZaraDownloadLogic.extractDownloadLinks(pageUrl, pageHtml, cleanQuery).forEach { link ->
                    val prev = directCandidates[link.url]
                    if (prev == null || link.score > prev.score) directCandidates[link.url] = link
                }
            }
        }

        (directCandidates.values.toList() + pageCandidates.take(4).map { url ->
            DiscoveredDownloadLink(
                url = url,
                title = "Source page: ${url.toHttpUrlOrNull()?.host ?: url}",
                sourcePage = url,
                extension = ZaraDownloadLogic.extensionOf(url),
                score = 5,
                isTrustedOfficial = listOf(".gov.in", ".nic.in", ".ac.in", ".edu").any { url.lowercase().contains(it) },
            )
        }).sortedByDescending { it.score }.take(12)
    }

    suspend fun inspectLink(url: String): LinkInspectionResult = withContext(Dispatchers.IO) {
        val parsed = url.trim().toHttpUrlOrNull()
            ?: return@withContext LinkInspectionResult(
                ok = false, originalUrl = url, finalUrl = url, httpStatus = 0,
                mimeType = "", contentLength = -1L, suggestedFilename = "",
                isDirectDownloadable = false, errorCode = "invalid_url",
                errorMessage = "Invalid URL: must start with http:// or https://",
            )
        val cleanUrl = parsed.toString()

        // Try HEAD first; fall back to ranged GET if server disallows HEAD or hides headers
        val headRes = runCatching {
            val req = Request.Builder().url(cleanUrl).head().header("User-Agent", UA).build()
            http.newCall(req).execute().use { resp ->
                Triple(resp.code, resp.request.url.toString(), resp.headers)
            }
        }.getOrNull()

        val headCode = headRes?.first ?: 0
        val headFinal = headRes?.second ?: cleanUrl
        val headHeaders = headRes?.third
        val headMime = headHeaders?.get("Content-Type").orEmpty().substringBefore(';').trim()
        val headLen = headHeaders?.get("Content-Length")?.toLongOrNull() ?: -1L
        val headDisp = headHeaders?.get("Content-Disposition")

        if (headRes != null && headCode in 200..299 && ZaraDownloadLogic.isDirectBinaryMime(headMime)) {
            val fname = ZaraDownloadLogic.sanitizeFilename(
                ZaraDownloadLogic.parseContentDispositionFilename(headDisp),
                headFinal,
                headMime,
            )
            return@withContext LinkInspectionResult(
                ok = true,
                originalUrl = cleanUrl,
                finalUrl = headFinal,
                httpStatus = headCode,
                mimeType = headMime,
                contentLength = headLen,
                suggestedFilename = fname,
                isDirectDownloadable = true,
            )
        }

        // Perform lightweight ranged GET (first 64 KB max) to follow redirects, inspect magic bytes, or extract HTML download links
        runCatching {
            val req = Request.Builder()
                .url(cleanUrl)
                .header("User-Agent", UA)
                .header("Accept", "*/*")
                .header("Range", "bytes=0-65535")
                .build()
            http.newCall(req).execute().use { resp ->
                val status = resp.code
                val finalUrl = resp.request.url.toString()
                val mime = resp.body?.contentType()?.toString().orEmpty().substringBefore(';').trim()
                val len = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                val disp = resp.header("Content-Disposition")
                val src = resp.body?.source()
                src?.request(65536L)
                val peekBytes = src?.buffer?.snapshot()?.toByteArray() ?: ByteArray(0)
                val peekText = String(peekBytes, Charsets.UTF_8)

                val authReq = ZaraDownloadLogic.looksLikeAuthOrLogin(status, finalUrl, peekText)
                val captchaReq = ZaraDownloadLogic.looksLikeCaptchaOrChallenge(peekText)

                if (status == 404 || status == 410) {
                    return@use LinkInspectionResult(
                        ok = false, originalUrl = cleanUrl, finalUrl = finalUrl, httpStatus = status,
                        mimeType = mime, contentLength = len, suggestedFilename = "",
                        isDirectDownloadable = false, errorCode = "invalid_or_expired_url",
                        errorMessage = "URL returned HTTP $status (file not found or expired).",
                    )
                }
                if (authReq || captchaReq) {
                    return@use LinkInspectionResult(
                        ok = false, originalUrl = cleanUrl, finalUrl = finalUrl, httpStatus = status,
                        mimeType = mime, contentLength = len, suggestedFilename = "",
                        isDirectDownloadable = false,
                        requiresAuthOrLogin = authReq,
                        requiresCaptchaOrHuman = captchaReq,
                        errorCode = if (captchaReq) "captcha_required" else "authentication_required",
                        errorMessage = if (captchaReq) {
                            "This website shows a human verification / CAPTCHA challenge. Please complete it in Chrome."
                        } else {
                            "This website requires login or authorization (HTTP $status). Please sign in first."
                        },
                    )
                }

                val isPdfMagic = peekText.trimStart().startsWith("%PDF-")
                val isBinary = status in 200..299 && (ZaraDownloadLogic.isDirectBinaryMime(mime) || isPdfMagic ||
                    ZaraDownloadLogic.extensionOf(finalUrl) == "pdf" && !peekText.trimStart().startsWith("<"))
                val effectiveMime = when {
                    isPdfMagic -> "application/pdf"
                    mime.isNotBlank() -> mime
                    else -> "application/octet-stream"
                }
                val fname = ZaraDownloadLogic.sanitizeFilename(
                    ZaraDownloadLogic.parseContentDispositionFilename(disp),
                    finalUrl,
                    effectiveMime,
                )
                val embeddedLinks = if (!isBinary && peekText.contains("<a", ignoreCase = true)) {
                    ZaraDownloadLogic.extractDownloadLinks(finalUrl, peekText)
                } else {
                    emptyList()
                }
                LinkInspectionResult(
                    ok = status in 200..299,
                    originalUrl = cleanUrl,
                    finalUrl = finalUrl,
                    httpStatus = status,
                    mimeType = effectiveMime,
                    contentLength = len,
                    suggestedFilename = fname,
                    isDirectDownloadable = isBinary,
                    embeddedDownloadLinks = embeddedLinks,
                    errorCode = if (status !in 200..299) "http_error_$status" else null,
                    errorMessage = if (status !in 200..299) "Server responded with HTTP $status." else null,
                )
            }
        }.getOrElse { e ->
            LinkInspectionResult(
                ok = false, originalUrl = cleanUrl, finalUrl = cleanUrl, httpStatus = 0,
                mimeType = "", contentLength = -1L, suggestedFilename = "",
                isDirectDownloadable = false, errorCode = "network_error",
                errorMessage = "Could not reach host: ${e.message ?: "network error"}",
            )
        }
    }

    private fun fetchHtml(url: String): String? = runCatching {
        val req = Request.Builder().url(url).header("User-Agent", UA).header("Accept", "text/html,*/*;q=0.8").build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val mime = resp.body?.contentType()?.toString().orEmpty()
            if (mime.isNotBlank() && "html" !in mime && "text" !in mime) return@use null
            val src = resp.body?.source() ?: return@use null
            src.request(350_000L)
            src.buffer.snapshot().utf8().take(350_000)
        }
    }.getOrNull()

    private fun extractDuckDuckGoLinks(html: String): List<Pair<String, String>> {
        val hrefRegex = Regex("""(?is)<a[^>]*class=["'][^"']*result__a[^"']*["'][^>]*href=["']([^"']+)["'][^>]*>(.*?)</a>""")
        val out = mutableListOf<Pair<String, String>>()
        for (m in hrefRegex.findAll(html)) {
            var href = m.groupValues[1].trim()
            if (href.startsWith("//")) href = "https:$href"
            val uddg = Regex("""[?&]uddg=([^&]+)""").find(href)?.groupValues?.get(1)
            val decodedUrl = if (uddg != null) runCatching { URLDecoder.decode(uddg, "UTF-8") }.getOrDefault(href) else href
            val title = m.groupValues[2].replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
            if (decodedUrl.startsWith("http")) out += decodedUrl to title
        }
        return out
    }
}

/**
 * Persistent shared DownloadTaskManager usable by Voice, Chat, Gemini tools, and pure-JVM tests.
 */
class ZaraDownloadTaskManager internal constructor(private val storageFile: File) {

    @Serializable
    private data class Snapshot(val version: Int = 1, val tasks: List<DownloadTask> = emptyList())

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }
    private val _tasks = MutableStateFlow(loadInternal())
    val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    @Synchronized
    fun createOrReuseTask(
        originalRequest: String,
        sourceUrl: String,
        finalUrl: String,
        filename: String,
        mimeType: String,
        method: DownloadMethod,
        allowDuplicate: Boolean = false,
    ): Pair<DownloadTask, Boolean> {
        val list = loadInternal().toMutableList()
        if (!allowDuplicate) {
            list.firstOrNull {
                (it.sourceUrl == sourceUrl || it.finalUrl == finalUrl || it.filename.equals(filename, ignoreCase = true)) &&
                    it.state in setOf(DownloadTaskState.QUEUED, DownloadTaskState.DOWNLOADING, DownloadTaskState.VERIFYING, DownloadTaskState.COMPLETED)
            }?.let { existing ->
                return existing to true
            }
        }
        val now = System.currentTimeMillis()
        val created = DownloadTask(
            taskId = "dl_${UUID.randomUUID().toString().take(8)}",
            originalRequest = originalRequest,
            sourceUrl = sourceUrl,
            finalUrl = finalUrl,
            filename = filename,
            mimeType = mimeType,
            state = DownloadTaskState.CREATED,
            method = method,
            createdAtMs = now,
            updatedAtMs = now,
        )
        list += created
        persist(list)
        return created to false
    }

    @Synchronized
    fun updateTask(taskId: String, transform: (DownloadTask) -> DownloadTask): DownloadTask? {
        val list = loadInternal().toMutableList()
        val idx = list.indexOfFirst { it.taskId == taskId }
        if (idx < 0) return null
        val updated = transform(list[idx]).copy(updatedAtMs = System.currentTimeMillis())
        list[idx] = updated
        persist(list)
        return updated
    }

    @Synchronized
    fun findTask(idOrQuery: String?): DownloadTask? {
        val list = loadInternal()
        if (idOrQuery.isNullOrBlank()) return list.lastOrNull()
        val q = idOrQuery.trim().lowercase(Locale.ROOT)
        return list.lastOrNull {
            it.taskId.equals(q, ignoreCase = true) ||
                it.filename.lowercase(Locale.ROOT).contains(q) ||
                it.sourceUrl.lowercase(Locale.ROOT).contains(q)
        }
    }

    @Synchronized
    fun listTasks(stateFilter: DownloadTaskState? = null): List<DownloadTask> {
        val list = loadInternal()
        return if (stateFilter == null) list.sortedByDescending { it.updatedAtMs }
        else list.filter { it.state == stateFilter }.sortedByDescending { it.updatedAtMs }
    }

    private fun loadInternal(): List<DownloadTask> {
        if (!storageFile.exists()) return emptyList()
        return runCatching { json.decodeFromString<Snapshot>(storageFile.readText(Charsets.UTF_8)).tasks }.getOrDefault(emptyList())
    }

    private fun persist(list: List<DownloadTask>) {
        val trimmed = if (list.size > 120) list.sortedByDescending { it.updatedAtMs }.take(120) else list
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            val payload = json.encodeToString(Snapshot(version = 1, tasks = trimmed))
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }
        _tasks.value = trimmed.sortedByDescending { it.updatedAtMs }
    }

    /**
     * Execute full download + completion verification via Android [DownloadManager] (`Environment.DIRECTORY_DOWNLOADS`).
     * Requires NO Accessibility service and NO `MANAGE_EXTERNAL_STORAGE` / `READ_MEDIA_*` runtime permission.
     */
    suspend fun downloadWithAndroidDownloadManager(
        context: Context,
        url: String,
        requestedFilename: String? = null,
        originalRequest: String = "",
        forceRetry: Boolean = false,
    ): DownloadTask = withContext(Dispatchers.IO) {
        val inspect = WebDownloadDiscovery.inspectLink(url)
        if (inspect.requiresAuthOrLogin || inspect.requiresCaptchaOrHuman) {
            val filename = ZaraDownloadLogic.sanitizeFilename(requestedFilename, url, null)
            val (t, _) = createOrReuseTask(
                originalRequest = originalRequest,
                sourceUrl = url,
                finalUrl = inspect.finalUrl,
                filename = filename,
                mimeType = inspect.mimeType.ifBlank { "text/html" },
                method = DownloadMethod.BROWSER_HANDOFF,
                allowDuplicate = true,
            )
            return@withContext updateTask(t.taskId) {
                it.copy(
                    state = DownloadTaskState.AUTHENTICATION_REQUIRED,
                    errorDetails = inspect.errorMessage,
                )
            }!!
        }
        if (!inspect.ok && inspect.errorCode != null && !inspect.isDirectDownloadable) {
            val filename = ZaraDownloadLogic.sanitizeFilename(requestedFilename, url, inspect.mimeType)
            val (t, _) = createOrReuseTask(
                originalRequest = originalRequest,
                sourceUrl = url,
                finalUrl = inspect.finalUrl,
                filename = filename,
                mimeType = inspect.mimeType.ifBlank { "application/octet-stream" },
                method = DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
                allowDuplicate = true,
            )
            return@withContext updateTask(t.taskId) {
                it.copy(state = DownloadTaskState.FAILED, errorDetails = inspect.errorMessage)
            }!!
        }

        // If user passed an HTML page URL instead of direct file link, pick best embedded downloadable PDF or report clearly!
        val effectiveInspect = if (!inspect.isDirectDownloadable && inspect.embeddedDownloadLinks.isNotEmpty()) {
            val topPdf = inspect.embeddedDownloadLinks.firstOrNull { it.extension == "pdf" }
                ?: inspect.embeddedDownloadLinks.first()
            WebDownloadDiscovery.inspectLink(topPdf.url)
        } else {
            inspect
        }

        if (!effectiveInspect.isDirectDownloadable) {
            val filename = ZaraDownloadLogic.sanitizeFilename(requestedFilename, effectiveInspect.finalUrl, effectiveInspect.mimeType)
            val (t, _) = createOrReuseTask(
                originalRequest = originalRequest,
                sourceUrl = url,
                finalUrl = effectiveInspect.finalUrl,
                filename = filename,
                mimeType = effectiveInspect.mimeType.ifBlank { "text/html" },
                method = DownloadMethod.BROWSER_HANDOFF,
                allowDuplicate = true,
            )
            return@withContext updateTask(t.taskId) {
                it.copy(
                    state = DownloadTaskState.FAILED,
                    errorDetails = effectiveInspect.errorMessage
                        ?: "Website does not expose a direct downloadable file at this URL (${effectiveInspect.mimeType}). Try search_download_sources or inspect embedded links.",
                )
            }!!
        }

        val finalName = ZaraDownloadLogic.sanitizeFilename(requestedFilename ?: effectiveInspect.suggestedFilename, effectiveInspect.finalUrl, effectiveInspect.mimeType)
        val (task, isDup) = createOrReuseTask(
            originalRequest = originalRequest,
            sourceUrl = url,
            finalUrl = effectiveInspect.finalUrl,
            filename = finalName,
            mimeType = effectiveInspect.mimeType,
            method = DownloadMethod.DIRECT_DOWNLOAD_MANAGER,
            allowDuplicate = forceRetry,
        )
        if (isDup && task.state == DownloadTaskState.COMPLETED && verifyExistingTaskFile(context, task)) {
            return@withContext task
        }

        val dm = runCatching { context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager }.getOrNull()
            ?: return@withContext updateTask(task.taskId) {
                it.copy(state = DownloadTaskState.FAILED, errorDetails = "Android DownloadManager service unavailable.")
            }!!

        val enqueueResult = runCatching {
            val req = DownloadManager.Request(Uri.parse(effectiveInspect.finalUrl)).apply {
                setTitle(finalName)
                setDescription("Zara AI Download")
                setMimeType(effectiveInspect.mimeType)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, finalName)
                setAllowedOverMetered(true)
                setAllowedOverRoaming(true)
            }
            dm.enqueue(req)
        }.getOrElse { ex ->
            val sec = ex is SecurityException
            return@withContext updateTask(task.taskId) {
                it.copy(
                    state = if (sec) DownloadTaskState.PERMISSION_REQUIRED else DownloadTaskState.FAILED,
                    errorDetails = if (sec) {
                        "Destination access unavailable: ${ex.message}"
                    } else {
                        "Android DownloadManager rejected the request: ${ex.message}"
                    },
                )
            }!!
        }

        updateTask(task.taskId) {
            it.copy(
                downloadId = enqueueResult,
                state = DownloadTaskState.QUEUED,
                totalBytes = effectiveInspect.contentLength,
            )
        }

        // Poll Android DownloadManager until terminal status or poll window expires (up to ~42s)
        var lastState = DownloadTaskState.QUEUED
        var dmStatus = DownloadManager.STATUS_PENDING
        var dmReason = 0
        var downloaded = 0L
        var total = effectiveInspect.contentLength
        var localUriStr: String? = null

        for (i in 0 until 84) {
            delay(500L)
            val query = DownloadManager.Query().setFilterById(enqueueResult)
            var keepWaiting = true
            runCatching {
                dm.query(query)?.use { c ->
                    if (c.moveToFirst()) {
                        dmStatus = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
                        dmReason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
                        downloaded = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
                        total = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
                        localUriStr = c.getString(c.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI))
                        when (dmStatus) {
                            DownloadManager.STATUS_RUNNING -> {
                                lastState = DownloadTaskState.DOWNLOADING
                                updateTask(task.taskId) { it.copy(state = DownloadTaskState.DOWNLOADING, bytesDownloaded = downloaded, totalBytes = total) }
                            }
                            DownloadManager.STATUS_PAUSED -> {
                                lastState = DownloadTaskState.PAUSED
                                updateTask(task.taskId) { it.copy(state = DownloadTaskState.PAUSED, bytesDownloaded = downloaded, totalBytes = total) }
                                if (dmReason == DownloadManager.PAUSED_WAITING_FOR_NETWORK && i > 10) {
                                    lastState = DownloadTaskState.INTERRUPTED
                                    keepWaiting = false
                                }
                            }
                            DownloadManager.STATUS_SUCCESSFUL,
                            DownloadManager.STATUS_FAILED,
                            -> keepWaiting = false
                        }
                    } else {
                        dmStatus = -1
                        keepWaiting = false
                    }
                }
            }
            if (!keepWaiting) break
        }

        if (dmStatus == -1) {
            return@withContext updateTask(task.taskId) {
                it.copy(state = DownloadTaskState.CANCELLED, errorDetails = "Download was cancelled or removed.")
            }!!
        }
        if (dmStatus == DownloadManager.STATUS_FAILED) {
            val reasonMsg = describeDownloadError(dmReason)
            return@withContext updateTask(task.taskId) {
                it.copy(
                    state = if (dmReason == DownloadManager.ERROR_HTTP_DATA_ERROR || dmReason == 401 || dmReason == 403) {
                        DownloadTaskState.AUTHENTICATION_REQUIRED
                    } else {
                        DownloadTaskState.FAILED
                    },
                    bytesDownloaded = downloaded,
                    totalBytes = total,
                    errorDetails = reasonMsg,
                )
            }!!
        }
        if (dmStatus != DownloadManager.STATUS_SUCCESSFUL) {
            return@withContext updateTask(task.taskId) {
                it.copy(
                    state = if (lastState == DownloadTaskState.INTERRUPTED) DownloadTaskState.INTERRUPTED else DownloadTaskState.DOWNLOADING,
                    bytesDownloaded = downloaded,
                    totalBytes = total,
                    errorDetails = if (lastState == DownloadTaskState.INTERRUPTED) "Network connection interrupted while downloading." else "Still downloading in background (use get_download_status).",
                )
            }!!
        }

        updateTask(task.taskId) { it.copy(state = DownloadTaskState.VERIFYING, bytesDownloaded = downloaded, totalBytes = total) }

        val contentUri = runCatching { dm.getUriForDownloadedFile(enqueueResult) }.getOrNull()
        val resolvedUriStr = contentUri?.toString() ?: localUriStr
        val verify = verifyUriOrFile(context, resolvedUriStr, finalName, effectiveInspect.mimeType, downloaded)
        return@withContext if (verify.verified) {
            val publicFile = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), finalName)
            val savedPath = publicFile.takeIf { it.exists() }?.absolutePath ?: resolvedUriStr
            if (effectiveInspect.mimeType.contains("pdf", ignoreCase = true) || finalName.endsWith(".pdf", true)) {
                runCatching {
                    ZaraKnowledgeStore.get(context).indexDocument(
                        title = finalName,
                        content = "Downloaded PDF: $finalName from ${effectiveInspect.finalUrl} (${downloaded} bytes)",
                        sourceUri = resolvedUriStr.orEmpty(),
                        category = "downloads",
                    )
                }
            }
            updateTask(task.taskId) {
                it.copy(
                    state = DownloadTaskState.COMPLETED,
                    destinationUri = resolvedUriStr,
                    localFilePath = savedPath,
                    mimeType = verify.detectedMime ?: effectiveInspect.mimeType,
                    bytesDownloaded = if (downloaded > 0) downloaded else total,
                    verificationResult = verify.reason,
                    completedAtMs = System.currentTimeMillis(),
                )
            }!!
        } else {
            updateTask(task.taskId) {
                it.copy(
                    state = DownloadTaskState.FAILED,
                    destinationUri = resolvedUriStr,
                    errorDetails = "File download completed but verification failed: ${verify.reason}",
                    verificationResult = verify.reason,
                )
            }!!
        }
    }

    fun syncAndGetStatus(context: Context, idOrQuery: String?): DownloadTask? {
        val existing = findTask(idOrQuery) ?: return null
        if (existing.downloadId <= 0L || existing.state in setOf(DownloadTaskState.COMPLETED, DownloadTaskState.CANCELLED)) {
            return existing
        }
        val dm = runCatching { context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager }.getOrNull() ?: return existing
        dm.query(DownloadManager.Query().setFilterById(existing.downloadId))?.use { c ->
            if (!c.moveToFirst()) return existing
            val st = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS))
            val dl = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR))
            val tot = c.getLong(c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES))
            val reason = c.getInt(c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON))
            return when (st) {
                DownloadManager.STATUS_RUNNING -> updateTask(existing.taskId) { it.copy(state = DownloadTaskState.DOWNLOADING, bytesDownloaded = dl, totalBytes = tot) }
                DownloadManager.STATUS_PAUSED -> updateTask(existing.taskId) { it.copy(state = DownloadTaskState.PAUSED, bytesDownloaded = dl, totalBytes = tot) }
                DownloadManager.STATUS_FAILED -> updateTask(existing.taskId) { it.copy(state = DownloadTaskState.FAILED, errorDetails = describeDownloadError(reason)) }
                DownloadManager.STATUS_SUCCESSFUL -> {
                    val uriStr = runCatching { dm.getUriForDownloadedFile(existing.downloadId)?.toString() }.getOrNull()
                        ?: existing.destinationUri
                    val ver = verifyUriOrFile(context, uriStr, existing.filename, existing.mimeType, dl)
                    updateTask(existing.taskId) {
                        it.copy(
                            state = if (ver.verified) DownloadTaskState.COMPLETED else DownloadTaskState.FAILED,
                            destinationUri = uriStr,
                            bytesDownloaded = dl,
                            totalBytes = tot,
                            verificationResult = ver.reason,
                            errorDetails = if (ver.verified) null else ver.reason,
                            completedAtMs = if (ver.verified) System.currentTimeMillis() else null,
                        )
                    }
                }
                else -> existing
            }
        }
        return existing
    }

    fun cancelTask(context: Context, idOrQuery: String?): DownloadTask? {
        val task = findTask(idOrQuery) ?: return null
        if (task.downloadId > 0L) {
            val dm = runCatching { context.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager }.getOrNull()
            runCatching { dm?.remove(task.downloadId) }
        }
        return updateTask(task.taskId) { it.copy(state = DownloadTaskState.CANCELLED, errorDetails = "Cancelled by user") }
    }

    suspend fun retryTask(context: Context, idOrQuery: String?): DownloadTask? {
        val task = findTask(idOrQuery) ?: return null
        return downloadWithAndroidDownloadManager(
            context = context,
            url = task.finalUrl.ifBlank { task.sourceUrl },
            requestedFilename = task.filename,
            originalRequest = task.originalRequest.ifBlank { "Retry ${task.filename}" },
            forceRetry = true,
        )
    }

    fun listDownloadsAndMediaStore(context: Context, query: String? = null, limit: Int = 20): List<DownloadTask> {
        val known = listTasks().toMutableList()
        val seenNames = known.map { it.filename.lowercase(Locale.ROOT) }.toMutableSet()
        // Query Android MediaStore.Downloads directly without requiring READ_MEDIA_IMAGES/VIDEO/AUDIO!
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
                val proj = arrayOf(
                    MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.MIME_TYPE,
                    MediaStore.Downloads.SIZE,
                    MediaStore.Downloads.DATE_MODIFIED,
                )
                val sel = if (!query.isNullOrBlank()) "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?" else null
                val args = if (!query.isNullOrBlank()) arrayOf("%${query.trim()}%") else null
                context.contentResolver.query(collection, proj, sel, args, "${MediaStore.Downloads.DATE_MODIFIED} DESC")
                    ?.use { c ->
                        val idCol = c.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                        val nameCol = c.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                        val mimeCol = c.getColumnIndexOrThrow(MediaStore.Downloads.MIME_TYPE)
                        val sizeCol = c.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                        val dateCol = c.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                        while (c.moveToNext() && known.size < limit * 2) {
                            val name = c.getString(nameCol) ?: continue
                            if (name.lowercase(Locale.ROOT) in seenNames) continue
                            val size = c.getLong(sizeCol)
                            if (size <= 0L) continue
                            val uri = android.content.ContentUris.withAppendedId(collection, c.getLong(idCol)).toString()
                            known += DownloadTask(
                                taskId = "ms_${c.getLong(idCol)}",
                                originalRequest = "MediaStore Download",
                                sourceUrl = uri,
                                finalUrl = uri,
                                filename = name,
                                mimeType = c.getString(mimeCol) ?: "application/octet-stream",
                                destinationUri = uri,
                                localFilePath = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), name).absolutePath,
                                bytesDownloaded = size,
                                totalBytes = size,
                                state = DownloadTaskState.COMPLETED,
                                verificationResult = "mediastore_downloads_indexed",
                                createdAtMs = c.getLong(dateCol) * 1000L,
                                updatedAtMs = c.getLong(dateCol) * 1000L,
                            )
                            seenNames += name.lowercase(Locale.ROOT)
                        }
                    }
            }
        }
        val q = query?.trim()?.lowercase(Locale.ROOT).orEmpty()
        return known
            .filter { q.isBlank() || it.filename.lowercase(Locale.ROOT).contains(q) || it.originalRequest.lowercase(Locale.ROOT).contains(q) }
            .sortedByDescending { it.updatedAtMs }
            .take(limit)
    }

    fun openDownloadedFile(context: Context, target: String): Pair<Boolean, String> {
        val task = findTask(target) ?: listDownloadsAndMediaStore(context, target, limit = 5).firstOrNull()
        val uriToOpen = when {
            task?.destinationUri != null -> resolveOpenableUri(context, task.destinationUri, task.localFilePath)
            task?.localFilePath != null -> resolveOpenableUri(context, null, task.localFilePath)
            target.startsWith("content://") -> Uri.parse(target)
            else -> null
        } ?: return false to "Could not find a verified downloaded file matching '$target'."

        val mime = task?.mimeType ?: context.contentResolver.getType(uriToOpen)
            ?: if (target.endsWith(".pdf", true) || task?.filename?.endsWith(".pdf", true) == true) "application/pdf" else "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriToOpen, mime)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val resolved = intent.resolveActivity(context.packageManager)
            ?: return false to "No app installed on this device can open $mime (${task?.filename ?: target})."
        return runCatching {
            context.startActivityAsAura(intent)
            true to "Opened ${task?.filename ?: target} in ${resolved.packageName}."
        }.getOrElse { e ->
            false to "Failed to open downloaded file: ${e.message}"
        }
    }

    private fun resolveOpenableUri(context: Context, uriStr: String?, filePath: String?): Uri? {
        if (!uriStr.isNullOrBlank()) {
            val u = Uri.parse(uriStr)
            if (u.scheme == "content") return u
            if (u.scheme == "file" && u.path != null) {
                val f = File(u.path!!)
                if (f.exists()) {
                    return runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f) }.getOrNull()
                }
            }
        }
        if (!filePath.isNullOrBlank()) {
            val f = File(filePath)
            if (f.exists()) {
                return runCatching { FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", f) }.getOrNull()
            }
        }
        return null
    }

    private fun verifyExistingTaskFile(context: Context, task: DownloadTask): Boolean =
        verifyUriOrFile(context, task.destinationUri, task.filename, task.mimeType, task.bytesDownloaded).verified

    private fun verifyUriOrFile(
        context: Context,
        uriStr: String?,
        filename: String,
        expectedMime: String?,
        reportedBytes: Long,
    ): DownloadVerificationOutcome {
        val header = ByteArray(512)
        var readLen = 0
        var actualSize = reportedBytes
        if (!uriStr.isNullOrBlank()) {
            val parsed = Uri.parse(uriStr)
            if (parsed.scheme == "content") {
                runCatching {
                    context.contentResolver.openInputStream(parsed)?.use { input ->
                        readLen = input.read(header).coerceAtLeast(0)
                    }
                    context.contentResolver.openAssetFileDescriptor(parsed, "r")?.use { afd ->
                        if (afd.length >= 0) actualSize = afd.length
                    }
                }
            } else if (parsed.scheme == "file" && parsed.path != null) {
                val f = File(parsed.path!!)
                if (!f.exists()) return DownloadVerificationOutcome(false, "Destination file does not exist on storage.")
                actualSize = f.length()
                runCatching { f.inputStream().use { readLen = it.read(header).coerceAtLeast(0) } }
            }
        } else {
            val publicFile = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), filename)
            if (publicFile.exists()) {
                actualSize = publicFile.length()
                runCatching { publicFile.inputStream().use { readLen = it.read(header).coerceAtLeast(0) } }
            }
        }
        return ZaraDownloadLogic.verifyDownloadedContent(
            expectedMime = expectedMime,
            filename = filename,
            fileSizeBytes = actualSize,
            headerBytes = header.copyOf(readLen),
        )
    }

    private fun describeDownloadError(reason: Int): String = when (reason) {
        DownloadManager.ERROR_CANNOT_RESUME -> "Download interrupted and cannot resume."
        DownloadManager.ERROR_DEVICE_NOT_FOUND -> "No external storage mounted for DownloadManager."
        DownloadManager.ERROR_FILE_ALREADY_EXISTS -> "Destination file already exists."
        DownloadManager.ERROR_FILE_ERROR -> "Storage write error during download."
        DownloadManager.ERROR_HTTP_DATA_ERROR -> "Network or HTTP stream interrupted."
        DownloadManager.ERROR_INSUFFICIENT_SPACE -> "Insufficient storage space on device."
        DownloadManager.ERROR_TOO_MANY_REDIRECTS -> "Too many HTTP redirects on download link."
        DownloadManager.ERROR_UNHANDLED_HTTP_CODE -> "Server rejected download with an unhandled HTTP code."
        DownloadManager.ERROR_UNKNOWN -> "Android DownloadManager reported an unknown failure."
        in 400..599 -> "Server rejected download with HTTP $reason."
        else -> "Download failed (DownloadManager reason=$reason)."
    }

    companion object {
        @Volatile
        private var instance: ZaraDownloadTaskManager? = null

        fun get(context: Context): ZaraDownloadTaskManager = instance ?: synchronized(this) {
            instance ?: ZaraDownloadTaskManager(
                File(context.applicationContext.filesDir, "zara_downloads/tasks.json"),
            ).also { instance = it }
        }

        fun forFile(file: File): ZaraDownloadTaskManager = ZaraDownloadTaskManager(file)
    }
}
