package com.example.security

import android.net.Uri
import android.text.Spannable
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import com.example.data.SearchEngine
import java.net.IDN
import java.util.Locale

object UrlSecurityHelper {

    private val BLOCKED_EXTERNAL_SCHEMES = setOf(
        "file", "content", "javascript", "data", "blob", "about", "moz-extension", "chrome"
    )

    private val ALLOWED_INTERNAL_SCHEMES = setOf(
        "http", "https", "about", "moz-extension"
    )

    private val BIDI_CONTROL_REGEX = Regex("[\u200E\u200F\u202A-\u202E\u2066-\u2069]")
    private val DOMAIN_LIKE_REGEX = Regex(
        "^(localhost|([a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,}|(\\d{1,3}\\.){3}\\d{1,3})(:\\d{1,5})?(/.*)?$"
    )

    /**
     * Only accept http:// and https:// URLs coming from external Android Intents.
     */
    fun isSafeExternalIntentUrl(uri: Uri?): Boolean {
        if (uri == null) return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        return scheme == "http" || scheme == "https"
    }

    /**
     * Checks whether GeckoSession should load this URL internally without prompting for an external app.
     */
    fun isInternalAllowedUrl(url: String): Boolean {
        val trimmed = sanitizeRawUrl(url)
        if (trimmed.isEmpty()) return false
        val scheme = Uri.parse(trimmed).scheme?.lowercase(Locale.ROOT) ?: return false
        return scheme in ALLOWED_INTERNAL_SCHEMES
    }

    /**
     * Checks if a URL targets an external Android application (intent://, tel:, mailto:, etc.)
     * while rejecting dangerous script/data schemes.
     */
    fun isExternalAppScheme(url: String): Boolean {
        val trimmed = sanitizeRawUrl(url)
        val scheme = Uri.parse(trimmed).scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme in ALLOWED_INTERNAL_SCHEMES) return false
        if (scheme in BLOCKED_EXTERNAL_SCHEMES) return false
        return true
    }

    /**
     * Normalizes user omnibox input into a safe URL or SearchEngine query.
     */
    fun normalizeInput(rawInput: String, searchEngine: SearchEngine): String {
        val cleaned = sanitizeRawUrl(rawInput)
        if (cleaned.isEmpty()) return "about:blank"

        val lower = cleaned.lowercase(Locale.ROOT)
        // Never allow manual javascript: / file: / data: injection via omnibox
        if (lower.startsWith("javascript:") || lower.startsWith("file:") || lower.startsWith("data:")) {
            return searchEngine.buildSearchUrl(cleaned)
        }
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("about:")) {
            return cleaned
        }
        if (!cleaned.contains(' ') && DOMAIN_LIKE_REGEX.matches(cleaned)) {
            return "https://$cleaned"
        }
        return searchEngine.buildSearchUrl(cleaned)
    }

    /**
     * Formats a URL for the address bar with anti-spoofing hardening:
     * - Strips bidi/RTL override characters
     * - Converts non-ASCII homograph hosts to ASCII Punycode
     * - Highlights the authoritative host/origin and mutes the rest of the path
     */
    fun formatDisplayUrl(
        rawUrl: String,
        hostColor: Int,
        mutedColor: Int,
        extensionNameResolver: ((String) -> String)? = null
    ): CharSequence {
        val safeUrl = sanitizeRawUrl(rawUrl).take(512)
        if (safeUrl.isEmpty() || safeUrl == "about:blank") return ""
        if (safeUrl.startsWith("moz-extension://")) {
            val label = extensionNameResolver?.invoke(safeUrl) ?: "Tiện ích mở rộng"
            return SpannableString(label).apply {
                setSpan(ForegroundColorSpan(hostColor), 0, length, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        val uri = runCatching { Uri.parse(safeUrl) }.getOrNull() ?: return safeUrl
        val rawHost = uri.host
        if (rawHost.isNullOrBlank()) return safeUrl

        val asciiHost = toSafeHost(rawHost)
        val portPart = if (uri.port != -1) ":${uri.port}" else ""
        val pathPart = buildString {
            uri.encodedPath?.takeIf { it.isNotEmpty() && it != "/" }?.let { append(it) }
            uri.encodedQuery?.takeIf { it.isNotEmpty() }?.let { append('?').append(it) }
        }.take(160)

        val schemePrefix = if (uri.scheme.equals("http", ignoreCase = true)) "http://" else ""
        val fullDisplay = "$schemePrefix$asciiHost$portPart$pathPart"
        val spannable = SpannableString(fullDisplay)

        // Mute everything first, then highlight authoritative host
        spannable.setSpan(
            ForegroundColorSpan(mutedColor),
            0,
            fullDisplay.length,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        val hostStart = schemePrefix.length
        val hostEnd = (hostStart + asciiHost.length).coerceAtMost(fullDisplay.length)
        spannable.setSpan(
            ForegroundColorSpan(hostColor),
            hostStart,
            hostEnd,
            Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        return spannable
    }

    fun extractHost(url: String?): String {
        if (url.isNullOrBlank()) return ""
        val uri = runCatching { Uri.parse(sanitizeRawUrl(url)) }.getOrNull() ?: return ""
        val host = uri.host ?: return ""
        return toSafeHost(host)
    }

    fun isHttpInsecure(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        return url.trim().startsWith("http://", ignoreCase = true)
    }

    private fun toSafeHost(host: String): String {
        val cleaned = sanitizeRawUrl(host)
        val hasNonAscii = cleaned.any { it.code > 127 }
        return if (hasNonAscii) {
            runCatching { IDN.toASCII(cleaned, IDN.ALLOW_UNASSIGNED) }.getOrDefault(cleaned)
        } else {
            cleaned.lowercase(Locale.ROOT)
        }
    }

    private fun sanitizeRawUrl(input: String): String =
        BIDI_CONTROL_REGEX.replace(input, "").trim()
}
