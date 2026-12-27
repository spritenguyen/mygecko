package com.example.userscript

import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

data class ParsedUserscriptMetadata(
    val name: String,
    val namespace: String,
    val version: String,
    val author: String,
    val description: String,
    val matches: List<String>,
    val includes: List<String>,
    val excludes: List<String>,
    val excludeMatches: List<String>,
    val grants: List<String>,
    val requires: List<String>,
    val resources: Map<String, String>,
    val connects: List<String>,
    val runAt: String,
    val noFrames: Boolean,
    val iconUrl: String,
    val updateUrl: String,
    val downloadUrl: String,
    val injectInto: String = "auto"
) {
    val effectiveGrants: List<String>
        get() = if (grants.isEmpty()) listOf("none") else grants

    val isGrantNone: Boolean
        get() = grants.isEmpty() || (grants.size == 1 && grants[0].equals("none", ignoreCase = true))

    val hasElevatedPermissions: Boolean
        get() = grants.any {
            it.equals("GM_xmlhttpRequest", ignoreCase = true) ||
                it.equals("GM.xmlHttpRequest", ignoreCase = true) ||
                it.equals("unsafeWindow", ignoreCase = true)
        }

    val allTargetPatterns: List<String>
        get() = (matches + includes).ifEmpty { listOf("*://*/*") }
}

/**
 * Parses Tampermonkey / Violentmonkey / Greasemonkey // ==UserScript== metadata blocks.
 * 100% self-authored, zero external dependencies.
 */
object UserscriptParser {

    private val HEADER_START_REGEX = Regex("""^\s*//\s*==UserScript==\s*$""")
    private val HEADER_END_REGEX = Regex("""^\s*//\s*==/UserScript==\s*$""")
    private val DIRECTIVE_REGEX = Regex("""^\s*//\s*@([A-Za-z0-9_:-]+)(?:\s+(.*))?$""")
    private val RESOURCE_SPLIT_REGEX = Regex("""^(\S+)\s+(\S+.*)$""")

    val VALID_RUN_AT = setOf("document-start", "document-body", "document-end", "document-idle")
    val VALID_INJECT_INTO = setOf("auto", "page", "content")

    fun parseInjectInto(sourceCode: String): String {
        var inHeader = false
        for (rawLine in sourceCode.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (!inHeader) {
                if (HEADER_START_REGEX.matches(line)) inHeader = true
                continue
            }
            if (HEADER_END_REGEX.matches(line)) break
            val m = DIRECTIVE_REGEX.matchEntire(line) ?: continue
            if (m.groupValues[1].trim().equals("inject-into", ignoreCase = true)) {
                val value = m.groupValues[2].trim().lowercase()
                if (value in VALID_INJECT_INTO) return value
            }
        }
        return "auto"
    }

    fun hasMetadataHeader(code: String): Boolean {
        var foundStart = false
        for (line in code.lineSequence()) {
            if (!foundStart) {
                if (HEADER_START_REGEX.matches(line)) foundStart = true
            } else if (HEADER_END_REGEX.matches(line)) {
                return true
            }
        }
        return false
    }

    fun isUserScriptUrl(rawUrl: String?): Boolean {
        if (rawUrl.isNullOrBlank()) return false
        val trimmed = rawUrl.trim()
        val lower = trimmed.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        val uriPath = runCatching { URI(trimmed).path?.lowercase() }.getOrNull()
        if (uriPath != null) {
            return uriPath.endsWith(".user.js")
        }
        return lower.substringBefore('?').substringBefore('#').endsWith(".user.js")
    }

    fun parse(sourceCode: String, fallbackName: String = "Untitled Userscript", sourceUrl: String = ""): ParsedUserscriptMetadata {
        var inHeader = false
        var name = ""
        var localizedName = ""
        var namespace = ""
        var version = "1.0.0"
        var author = ""
        var description = ""
        var localizedDescription = ""
        var runAt = "document-idle"
        var injectInto = "auto"
        var noFrames = false
        var iconUrl = ""
        var updateUrl = ""
        var downloadUrl = ""

        val matches = mutableListOf<String>()
        val includes = mutableListOf<String>()
        val excludes = mutableListOf<String>()
        val excludeMatches = mutableListOf<String>()
        val grants = mutableListOf<String>()
        val requires = mutableListOf<String>()
        val resources = linkedMapOf<String, String>()
        val connects = mutableListOf<String>()

        for (rawLine in sourceCode.lineSequence()) {
            val line = rawLine.trimEnd('\r')
            if (!inHeader) {
                if (HEADER_START_REGEX.matches(line)) {
                    inHeader = true
                }
                continue
            }
            if (HEADER_END_REGEX.matches(line)) {
                break
            }

            val m = DIRECTIVE_REGEX.matchEntire(line) ?: continue
            val key = m.groupValues[1].trim()
            val value = m.groupValues[2].trim()

            when (key.lowercase()) {
                "name" -> if (name.isBlank() && value.isNotBlank()) name = value
                "name:vi" -> if (value.isNotBlank()) localizedName = value
                "namespace" -> if (namespace.isBlank() && value.isNotBlank()) namespace = value
                "version" -> if (value.isNotBlank()) version = value
                "author" -> if (author.isBlank() && value.isNotBlank()) author = value
                "description" -> if (description.isBlank() && value.isNotBlank()) description = value
                "description:vi" -> if (value.isNotBlank()) localizedDescription = value
                "match" -> if (value.isNotBlank()) matches += value
                "include" -> if (value.isNotBlank()) includes += value
                "exclude" -> if (value.isNotBlank()) excludes += value
                "exclude-match" -> if (value.isNotBlank()) excludeMatches += value
                "grant" -> if (value.isNotBlank() && value !in grants) grants += value
                "require" -> if (value.isNotBlank() && value !in requires) requires += value
                "resource" -> {
                    val resMatch = RESOURCE_SPLIT_REGEX.matchEntire(value)
                    if (resMatch != null) {
                        val resName = resMatch.groupValues[1].trim()
                        val resUrl = resMatch.groupValues[2].trim()
                        if (resName.isNotBlank() && resUrl.isNotBlank()) {
                            resources[resName] = resUrl
                        }
                    }
                }
                "connect" -> if (value.isNotBlank() && value !in connects) connects += value
                "run-at" -> {
                    val normalized = value.lowercase()
                    if (normalized in VALID_RUN_AT) runAt = normalized
                }
                "inject-into" -> {
                    val normalized = value.lowercase()
                    if (normalized in VALID_INJECT_INTO) injectInto = normalized
                }
                "noframes" -> noFrames = true
                "icon", "iconurl", "defaulticon", "icon64", "icon64url" -> {
                    if (iconUrl.isBlank() && value.isNotBlank()) iconUrl = value
                }
                "updateurl" -> if (updateUrl.isBlank() && value.isNotBlank()) updateUrl = value
                "downloadurl" -> if (downloadUrl.isBlank() && value.isNotBlank()) downloadUrl = value
            }
        }

        val resolvedName = localizedName.ifBlank { name }.ifBlank { fallbackName }
        val resolvedDescription = localizedDescription.ifBlank { description }
        val resolvedNamespace = namespace.ifBlank {
            runCatching { URI(sourceUrl).host }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: "local.ndb.browser"
        }

        return ParsedUserscriptMetadata(
            name = resolvedName,
            namespace = resolvedNamespace,
            version = version,
            author = author,
            description = resolvedDescription,
            matches = matches,
            includes = includes,
            excludes = excludes,
            excludeMatches = excludeMatches,
            grants = grants,
            requires = requires,
            resources = resources,
            connects = connects,
            runAt = runAt,
            noFrames = noFrames,
            iconUrl = iconUrl,
            updateUrl = updateUrl,
            downloadUrl = downloadUrl.ifBlank { sourceUrl },
            injectInto = injectInto
        )
    }

    fun listToJson(list: List<String>): String = JSONArray(list).toString()

    fun jsonToList(json: String): List<String> {
        if (json.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(json)
            List(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun mapToJson(map: Map<String, String>): String {
        val obj = JSONObject()
        map.forEach { (k, v) -> obj.put(k, v) }
        return obj.toString()
    }

    fun jsonToMap(json: String): Map<String, String> {
        if (json.isBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            val result = linkedMapOf<String, String>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                result[key] = obj.optString(key)
            }
            result
        }.getOrDefault(emptyMap())
    }

    fun defaultTemplate(): String = """
        // ==UserScript==
        // @name         New NDB Userscript
        // @namespace    https://ndb.browser/
        // @version      1.0.0
        // @description  Tùy biến trang web bằng Userscript native trên NDB Browser
        // @author       You
        // @match        https://example.com/*
        // @grant        GM_addStyle
        // @grant        GM_getValue
        // @grant        GM_setValue
        // @grant        GM_registerMenuCommand
        // @run-at       document-idle
        // ==/UserScript==

        (function() {
            'use strict';

            // Ví dụ: thêm CSS tùy chỉnh
            // GM_addStyle('body { font-size: 16px !important; }');

            // Ví dụ: đăng ký nút lệnh trong Menu chính của trình duyệt
            GM_registerMenuCommand('Chạy lệnh thử nghiệm', () => {
                alert('Xin chào từ NDB Userscript Engine!');
            });
        })();
    """.trimIndent()
}
