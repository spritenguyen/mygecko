package com.example.userscript

import com.example.data.db.UserscriptEntity
import java.net.URI

/**
 * Evaluates @match, @include, @exclude, @exclude-match, and @noframes rules
 * following Tampermonkey / Violentmonkey / WebExtension match pattern semantics.
 */
object UserscriptMatcher {

    private val MATCH_PATTERN_REGEX = Regex("""^(\*|http|https)://([^/]+)(/.*)$""")

    fun matchesScript(script: UserscriptEntity, url: String, isTopFrame: Boolean): Boolean {
        if (!script.enabled) return false
        if (script.noFrames && !isTopFrame) return false

        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        // Never inject userscripts into internal browser / extension / local file pages
        if (scheme != "http" && scheme != "https") return false

        val excludeMatches = UserscriptParser.jsonToList(script.excludeMatchesJson)
        if (excludeMatches.any { matchesWebExtPattern(it, url, uri) }) return false

        val excludes = UserscriptParser.jsonToList(script.excludesJson)
        if (excludes.any { matchesIncludePattern(it, url) }) return false

        val matches = UserscriptParser.jsonToList(script.matchesJson)
        val includes = UserscriptParser.jsonToList(script.includesJson)

        // If neither @match nor @include is specified, match all http/https pages (Tampermonkey default)
        if (matches.isEmpty() && includes.isEmpty()) return true

        val matchedByMatch = matches.any { matchesWebExtPattern(it, url, uri) }
        if (matchedByMatch) return true

        return includes.any { matchesIncludePattern(it, url) }
    }

    fun matchesWebExtPattern(rawPattern: String, url: String, parsedUri: URI? = null): Boolean {
        val pattern = rawPattern.trim()
        if (pattern.isEmpty()) return false
        if (pattern == "<all_urls>" || pattern == "*") return true

        val uri = parsedUri ?: runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val pathAndQuery = buildString {
            append(uri.rawPath?.ifEmpty { "/" } ?: "/")
            if (!uri.rawQuery.isNullOrEmpty()) {
                append('?').append(uri.rawQuery)
            }
        }

        val m = MATCH_PATTERN_REGEX.matchEntire(pattern) ?: return matchesIncludePattern(pattern, url)
        val pScheme = m.groupValues[1].lowercase()
        val pHost = m.groupValues[2].lowercase()
        val pPath = m.groupValues[3]

        val schemeOk = when (pScheme) {
            "*" -> scheme == "http" || scheme == "https"
            else -> scheme == pScheme
        }
        if (!schemeOk) return false

        val hostOk = when {
            pHost == "*" -> true
            pHost.startsWith("*.") -> {
                val baseDomain = pHost.removePrefix("*.")
                host == baseDomain || host.endsWith(".$baseDomain")
            }
            pHost.contains("*") -> globToRegex(pHost).matches(host)
            else -> host == pHost
        }
        if (!hostOk) return false

        return globToRegex(pPath).matches(pathAndQuery)
    }

    fun matchesIncludePattern(rawPattern: String, url: String): Boolean {
        val pattern = rawPattern.trim()
        if (pattern.isEmpty()) return false
        if (pattern == "*" || pattern == "<all_urls>") return true

        // Regex syntax: /pattern/flags
        if (pattern.startsWith("/") && pattern.length > 2) {
            val lastSlash = pattern.lastIndexOf('/')
            if (lastSlash > 0) {
                val body = pattern.substring(1, lastSlash)
                val flags = pattern.substring(lastSlash + 1)
                val options = mutableSetOf<RegexOption>()
                if ('i' in flags) options += RegexOption.IGNORE_CASE
                if ('m' in flags) options += RegexOption.MULTILINE
                if ('s' in flags) options += RegexOption.DOT_MATCHES_ALL
                return runCatching { Regex(body, options).containsMatchIn(url) }.getOrDefault(false)
            }
        }

        // Handle Tampermonkey ".tld" wildcard (e.g. https://www.google.tld/*)
        val expanded = pattern.replace(".tld/", ".__NDB_TLD__/")
            .replace(".tld*", ".__NDB_TLD__*")
        val regexStr = buildString {
            append('^')
            var i = 0
            while (i < expanded.length) {
                if (expanded.startsWith("__NDB_TLD__", i)) {
                    append("""[a-z0-9-]+(?:\.[a-z0-9-]+)?""")
                    i += "__NDB_TLD__".length
                } else {
                    val ch = expanded[i]
                    if (ch == '*') {
                        append(".*")
                    } else {
                        append(Regex.escape(ch.toString()))
                    }
                    i++
                }
            }
            append('$')
        }
        return runCatching { Regex(regexStr, RegexOption.IGNORE_CASE).matches(url) }.getOrDefault(false)
    }

    private fun globToRegex(glob: String): Regex {
        val sb = StringBuilder("^")
        for (ch in glob) {
            if (ch == '*') {
                sb.append(".*")
            } else {
                sb.append(Regex.escape(ch.toString()))
            }
        }
        sb.append('$')
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }
}
