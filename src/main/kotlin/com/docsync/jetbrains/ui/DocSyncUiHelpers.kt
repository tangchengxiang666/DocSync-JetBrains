package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DriftItem
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

enum class TargetStatusLevel {
    READY,
    READ_ONLY,
    WARNING,
    UNCONFIGURED
}

data class TargetStatusInfo(
    val level: TargetStatusLevel,
    val badgeText: String,
    val tooltipText: String,
    val bannerSummary: String,
    val platformKey: String,
    val platformName: String,
    val isSyncable: Boolean,
    val disabledReason: String?
)

data class PathDisplayParts(
    val prefix: String,
    val tail: String
)

data class MappingColumnSpec(
    val title: String,
    val enabled: Boolean,
    val tooltip: String
)

sealed class LocalBaselineResult {
    data class MatchedJson(
        val leftJson: String,
        val rightJson: String,
        val leftTitle: String,
        val rightTitle: String,
        val sourceFileName: String
    ) : LocalBaselineResult()

    data class Unavailable(
        val reason: String
    ) : LocalBaselineResult()
}

data class EndpointRowSnapshot(
    val rowId: Long,
    val endpointKey: String,
    val method: String,
    val path: String,
    val moduleName: String,
    val sourceFile: String
)

data class SyncGroupSnapshot(
    val target: ResolvedTarget?,
    val label: String,
    val rows: List<EndpointRowSnapshot>
)

data class PatchCoverageResult(
    val validJson: Boolean,
    val missingEndpoints: List<String>,
    val extraEndpoints: List<String>,
    val ambiguousEndpoints: List<String> = emptyList(),
    val errorReason: String? = null
) {
    val isCompleteAndExact: Boolean
        get() = validJson &&
            errorReason == null &&
            missingEndpoints.isEmpty() &&
            extraEndpoints.isEmpty() &&
            ambiguousEndpoints.isEmpty()
}

enum class GroupedScanOutcome {
    ALL_SUCCEEDED,
    PARTIAL_FAILURE,
    ALL_FAILED,
    CANCELED
}

object DocSyncUiHelpers {

    private val PRETTY_GSON = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    private val TEMPLATE_PARAM_REGEX = Regex("""\{[^/}]+\}""")
    private val SCHEME_AUTHORITY_REGEX = Regex("""^([A-Za-z][A-Za-z0-9+.-]*)://([^/?#]*)(.*)$""")

    /**
     * Computes a lightweight fingerprint of DocSyncSettings.State without any disk I/O (safe on EDT).
     */
    fun computeStateFingerprint(state: DocSyncSettings.State): String {
        val mappingsKey = state.moduleMappings.joinToString(";") {
            "${it.moduleOrPath.trim()}|${it.apifoxModuleId.trim()}|${it.apifoxTargetFolderId.trim()}|${it.srcDirOverride.trim()}"
        }
        return listOf(
            state.cliPath.trim().ifBlank { "docsync" },
            state.docSourceType.trim(),
            state.srcDir.trim(),
            state.specPath.trim(),
            state.specUrl.trim(),
            state.apifoxProjectId.trim(),
            state.apifoxModuleId.trim(),
            state.apifoxTargetFolderId.trim(),
            state.apifoxBaseUrl.trim(),
            state.apifoxOverwriteBehavior.trim(),
            state.postmanCollection.trim(),
            state.postmanTargetFolder.trim(),
            state.postmanBaseUrl.trim(),
            state.yapiUrl.trim(),
            state.yapiProjectId.trim(),
            state.yapiCat.trim(),
            state.yapiMerge.trim(),
            state.apipostProjectId.trim(),
            state.apipostTargetFolder.trim(),
            state.apipostUrl.trim(),
            state.apipostOverwriteBehavior.trim(),
            mappingsKey
        ).joinToString("#")
    }

    /**
     * Computes the full effective config fingerprint including .docsyncrc.yaml/.yml content hash.
     * Must be called off EDT when disk I/O is involved.
     */
    fun computeEffectiveConfigFingerprint(state: DocSyncSettings.State, projectBasePath: String?): String {
        val stateFp = computeStateFingerprint(state)
        val rcFile = findRcFile(projectBasePath)
        val rcFp = if (rcFile != null && rcFile.isFile) {
            try {
                val bytes = rcFile.readBytes()
                val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
                val hex = digest.joinToString("") { "%02x".format(it) }
                "${rcFile.name}:${bytes.size}:$hex"
            } catch (_: Exception) {
                "${rcFile.name}:unreadable"
            }
        } else {
            "no-rc"
        }
        return "$stateFp||rc=$rcFp"
    }

    /**
     * Sanitizes any URL for display, stripping userinfo, query parameters, and fragments.
     * Handles non-RFC hostnames with underscores (where URI.host is null) and malformed strings
     * without ever echoing raw sensitive query/userinfo back to the UI.
     */
    fun sanitizeDisplayUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val withoutQueryOrFrag = trimmed.substringBefore('?').substringBefore('#').trim()
        if (withoutQueryOrFrag.isEmpty()) return "<已脱敏 URL>"

        val match = SCHEME_AUTHORITY_REGEX.matchEntire(withoutQueryOrFrag)
        if (match != null) {
            val scheme = match.groupValues[1].lowercase()
            val rawAuthority = match.groupValues[2]
            val rawPath = match.groupValues[3]
            val cleanAuthority = rawAuthority.substringAfterLast('@').trim()
            if (cleanAuthority.isEmpty() || cleanAuthority.any { it.isWhitespace() }) {
                return "<已脱敏 URL>"
            }
            val shortPath = if (rawPath.length > 36) "…${rawPath.takeLast(33)}" else rawPath
            return "$scheme://$cleanAuthority$shortPath"
        }

        return try {
            val uri = URI(withoutQueryOrFrag)
            val scheme = uri.scheme
            val host = uri.host
            if (!scheme.isNullOrBlank() && !host.isNullOrBlank()) {
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                val rawPath = uri.rawPath.orEmpty()
                val shortPath = if (rawPath.length > 36) "…${rawPath.takeLast(33)}" else rawPath
                "$scheme://$host$portPart$shortPath"
            } else {
                "<已脱敏 URL>"
            }
        } catch (_: Exception) {
            "<已脱敏 URL>"
        }
    }

    fun compactFileName(rawPath: String): String {
        val trimmed = rawPath.trim().replace('\\', '/')
        if (trimmed.isEmpty()) return ""
        val idx = trimmed.lastIndexOf('/')
        return if (idx >= 0 && idx < trimmed.length - 1) trimmed.substring(idx + 1) else trimmed
    }

    fun splitPathSegments(rawPath: String): PathDisplayParts {
        val path = rawPath.trim()
        if (path.isEmpty() || path == "/") return PathDisplayParts("", path.ifEmpty { "/" })
        if (path.length <= 28) {
            return PathDisplayParts("", path)
        }
        val segmentStarts = mutableListOf<Int>()
        var i = 0
        while (i < path.length) {
            if (path[i] != '/' && (i == 0 || path[i - 1] == '/')) {
                segmentStarts.add(i)
            }
            i++
        }
        if (segmentStarts.size <= 2) {
            return PathDisplayParts("", path)
        }
        val secondLastSegStart = segmentStarts[segmentStarts.size - 2]
        val splitIdx = if (secondLastSegStart > 0 && path[secondLastSegStart - 1] == '/') {
            secondLastSegStart - 1
        } else {
            secondLastSegStart
        }
        if (splitIdx <= 0) return PathDisplayParts("", path)
        return PathDisplayParts(path.substring(0, splitIdx), path.substring(splitIdx))
    }

    /**
     * Single-line smart ellipsis for endpoint paths in narrow headers:
     * - Keeps the full gray prefix + bold tail when it fits within [availableWidth].
     * - When constrained, preserves the recognizable bold tail and elides the gray prefix (e.g. "/api/v2/…").
     * - When even the bold tail overflows, preserves the recognizable end of the tail with leading "…".
     * Never mutates or rewrites the real path (trailing slashes are preserved verbatim).
     */
    fun elidePathForWidth(
        rawPath: String,
        availableWidth: Int,
        measurePrefix: (String) -> Int,
        measureTail: (String) -> Int
    ): PathDisplayParts {
        val parts = splitPathSegments(rawPath)
        if (availableWidth <= 0) return parts
        val fullPrefixW = if (parts.prefix.isNotEmpty()) measurePrefix(parts.prefix) else 0
        val fullTailW = measureTail(parts.tail)
        if (fullPrefixW + fullTailW <= availableWidth) {
            return parts
        }

        val ellipsis = "…"
        if (parts.prefix.isNotEmpty() && fullTailW <= availableWidth) {
            val prefixBudget = availableWidth - fullTailW
            val ellipsisW = measurePrefix(ellipsis)
            if (ellipsisW <= prefixBudget) {
                var lo = 0
                var hi = parts.prefix.length - 1
                var bestLen = 0
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    val candidate = parts.prefix.substring(0, mid) + ellipsis
                    if (measurePrefix(candidate) <= prefixBudget) {
                        bestLen = mid
                        lo = mid + 1
                    } else {
                        hi = mid - 1
                    }
                }
                val elidedPrefix = if (bestLen > 0) parts.prefix.substring(0, bestLen) + ellipsis else ellipsis
                return PathDisplayParts(elidedPrefix, parts.tail)
            }
        }

        val tailEllipsisW = measureTail(ellipsis)
        if (tailEllipsisW >= availableWidth) {
            return PathDisplayParts("", ellipsis)
        }
        val tail = parts.tail
        var lo = 0
        var hi = tail.length
        var bestKeep = 0
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val candidate = ellipsis + tail.substring(tail.length - mid)
            if (measureTail(candidate) <= availableWidth) {
                bestKeep = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        val elidedTail = if (bestKeep > 0) ellipsis + tail.substring(tail.length - bestKeep) else ellipsis
        return PathDisplayParts("", elidedTail)
    }

    fun formatFieldTransition(item: DriftItem, useChinese: Boolean): String? {
        return when (item.changeType.lowercase()) {
            "type_changed" -> {
                if (item.oldType.isNotBlank() || item.newType.isNotBlank()) {
                    "${item.oldType.ifBlank { "—" }} → ${item.newType.ifBlank { "—" }}"
                } else {
                    null
                }
            }
            "required_changed" -> {
                val msg = item.message
                when {
                    msg.contains("optional -> required", ignoreCase = true) ||
                        msg.contains("false -> true", ignoreCase = true) ->
                        if (useChinese) "可选 → 必填" else "optional → required"
                    msg.contains("required -> optional", ignoreCase = true) ||
                        msg.contains("true -> false", ignoreCase = true) ->
                        if (useChinese) "必填 → 可选" else "required → optional"
                    else -> null
                }
            }
            else -> null
        }
    }

    fun matchesEndpointQuery(
        drift: EndpointDrift,
        moduleName: String,
        rawQuery: String
    ): Boolean {
        val q = rawQuery.trim().lowercase()
        if (q.isEmpty()) return true
        val terms = q.split(Regex("\\s+")).filter { it.isNotEmpty() }
        return terms.all { term ->
            drift.method.lowercase().contains(term) ||
                drift.path.lowercase().contains(term) ||
                drift.key.lowercase().contains(term) ||
                moduleName.lowercase().contains(term) ||
                drift.items.any { item ->
                    item.path.lowercase().contains(term) ||
                        item.changeType.lowercase().contains(term) ||
                        item.message.lowercase().contains(term) ||
                        item.oldType.lowercase().contains(term) ||
                        item.newType.lowercase().contains(term)
                }
        }
    }

    fun evaluateGroupedScanOutcome(
        succeededModules: Int,
        failedModules: Int,
        canceled: Boolean
    ): GroupedScanOutcome {
        return when {
            canceled -> GroupedScanOutcome.CANCELED
            succeededModules == 0 && failedModules > 0 -> GroupedScanOutcome.ALL_FAILED
            failedModules > 0 -> GroupedScanOutcome.PARTIAL_FAILURE
            else -> GroupedScanOutcome.ALL_SUCCEEDED
        }
    }

    /**
     * Describes the effective CLI sync target lines strictly matching DocSyncCliRunner.kt flag rules.
     * In config mode, never uses leftover manual UI fields or guessed default overwrite strategies.
     */
    fun describeEffectiveTargetLines(
        state: DocSyncSettings.State,
        projectBasePath: String?,
        target: ResolvedTarget?
    ): List<String> {
        val cliSourceType = DocSyncSettings.effectiveCliSourceType(state, projectBasePath)
        val lines = mutableListOf<String>()
        val effectiveSrc = target?.srcDir?.trim().orEmpty().ifBlank { state.srcDir.trim() }
        if (effectiveSrc.isNotBlank()) {
            lines.add("源码目录：$effectiveSrc")
        }

        when (cliSourceType) {
            "config" -> {
                val rcFile = findRcFile(projectBasePath)
                val rc = rcFile?.let { DocSyncSettings.parseRcDocSources(it) }
                val platformKey = DocSyncSettings.activePlatformKey(state, projectBasePath)
                val platformName = DocSyncSettings.platformDisplayName(platformKey)
                lines.add("文档源配置：.docsyncrc.yaml（识别平台：$platformName）")
                when (platformKey) {
                    "apifox" -> rc?.apifoxProject?.takeIf { it.isNotBlank() }?.let { lines.add("项目（配置解析）：$it") }
                    "postman" -> rc?.postmanCollection?.takeIf { it.isNotBlank() }?.let { lines.add("Collection（配置解析）：$it") }
                    "yapi" -> rc?.yapiUrl?.takeIf { it.isNotBlank() }?.let { lines.add("服务地址（配置解析）：${sanitizeDisplayUrl(it)}") }
                    "apipost" -> rc?.apipostProject?.takeIf { it.isNotBlank() }?.let { lines.add("项目（配置解析）：$it") }
                    "spec" -> rc?.spec?.takeIf { it.isNotBlank() }?.let { lines.add("本地文件（配置解析）：$it") }
                    "spec_url" -> rc?.specUrl?.takeIf { it.isNotBlank() }?.let { lines.add("远程 URL（配置解析）：${sanitizeDisplayUrl(it)}") }
                }
                val folderOverride = target?.apifoxTargetFolderId?.trim().orEmpty()
                if (folderOverride.isNotBlank()) {
                    lines.add("目标目录覆盖（--target-folder-path）：$folderOverride")
                } else {
                    lines.add("模块 / 目录 / 冲突策略：由 .docsyncrc.yaml 与 CLI 运行时解析")
                }
            }
            "apifox" -> {
                if (state.apifoxProjectId.isNotBlank()) lines.add("Apifox 项目 ID：${state.apifoxProjectId.trim()}")
                val effectiveModId = resolveNumericId(target?.apifoxModuleId, state.apifoxModuleId)
                if (effectiveModId != null) {
                    lines.add("Apifox 模块 ID：$effectiveModId")
                }
                val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.apifoxTargetFolderId).trim()
                if (folderVal.isNotBlank()) {
                    lines.add("Apifox 目标目录：$folderVal")
                }
                val overwrite = state.apifoxOverwriteBehavior.trim().ifBlank { "OVERWRITE_EXISTING" }
                lines.add("Apifox 冲突策略：$overwrite")
            }
            "postman" -> {
                if (state.postmanCollection.isNotBlank()) lines.add("Postman Collection：${state.postmanCollection.trim()}")
                val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.postmanTargetFolder).trim()
                if (folderVal.isNotBlank()) {
                    lines.add("Postman 目标目录：$folderVal")
                }
            }
            "yapi" -> {
                if (state.yapiUrl.isNotBlank()) lines.add("YApi 服务地址：${sanitizeDisplayUrl(state.yapiUrl)}")
                val yapiProject = resolveNumericId(target?.apifoxModuleId, state.yapiProjectId)
                if (yapiProject != null) {
                    lines.add("YApi 项目 ID：$yapiProject")
                }
                val catVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.yapiCat).trim()
                if (catVal.isNotBlank()) {
                    lines.add("YApi 目标分类：$catVal")
                }
                val merge = state.yapiMerge.trim().ifBlank { "good" }
                lines.add("YApi 合并策略：$merge")
            }
            "apipost" -> {
                if (state.apipostProjectId.isNotBlank()) lines.add("ApiPost 项目 ID：${state.apipostProjectId.trim()}")
                val folderVal = (target?.apifoxTargetFolderId?.ifBlank { null } ?: state.apipostTargetFolder).trim()
                if (folderVal.isNotBlank()) {
                    lines.add("ApiPost 目标目录：$folderVal")
                }
                val overwrite = state.apipostOverwriteBehavior.trim().ifBlank { "OVERWRITE_EXISTING" }
                lines.add("ApiPost 冲突策略：$overwrite")
            }
            "spec" -> {
                if (state.specPath.isNotBlank()) lines.add("本地 OpenAPI 文件：${state.specPath.trim()}")
                lines.add("同步方式：原位合并 (--apply)")
            }
            "spec_url" -> {
                if (state.specUrl.isNotBlank()) lines.add("远程 OpenAPI URL：${sanitizeDisplayUrl(state.specUrl)}")
                lines.add("同步方式：只读（不支持回写）")
            }
        }
        return lines
    }

    fun describeTargetStatus(
        state: DocSyncSettings.State,
        projectBasePath: String?,
        isDocConfigured: Boolean,
        isSyncConfigured: Boolean,
        syncDisabledReason: String?,
        activeTarget: ResolvedTarget? = null,
        groupedMode: Boolean = false,
        groupedCount: Int = 0
    ): TargetStatusInfo {
        val cliSourceType = DocSyncSettings.effectiveCliSourceType(state, projectBasePath)
        val platformKey = DocSyncSettings.activePlatformKey(state, projectBasePath)
        val platformName = DocSyncSettings.platformDisplayName(platformKey)
        val rcSources = if (cliSourceType == "config") {
            findRcFile(projectBasePath)?.let { DocSyncSettings.parseRcDocSources(it) }
        } else {
            null
        }

        val targetDetail = buildTargetDescriptor(
            state = state,
            cliSourceType = cliSourceType,
            rcSources = rcSources,
            platformKey = platformKey,
            activeTarget = activeTarget,
            groupedMode = groupedMode,
            groupedCount = groupedCount
        )

        val strategyText = buildStrategyDescriptor(state, cliSourceType)

        val level = when {
            !isDocConfigured -> TargetStatusLevel.UNCONFIGURED
            platformKey == "spec_url" -> TargetStatusLevel.READ_ONLY
            !isSyncConfigured -> TargetStatusLevel.WARNING
            else -> TargetStatusLevel.READY
        }

        val badgeText = when (level) {
            TargetStatusLevel.UNCONFIGURED -> "未配置文档源"
            TargetStatusLevel.READ_ONLY -> {
                val hostPart = targetDetail.ifBlank { "只读" }
                "$platformName · 只读 ($hostPart)"
            }
            TargetStatusLevel.WARNING -> {
                if (targetDetail.isNotBlank()) "$platformName · $targetDetail（不可同步）"
                else "$platformName（不可同步）"
            }
            TargetStatusLevel.READY -> {
                if (targetDetail.isNotBlank()) "$platformName · $targetDetail" else platformName
            }
        }

        val tooltipLines = mutableListOf<String>()
        tooltipLines.add("文档源：$platformName" + if (cliSourceType == "config") "（由 .docsyncrc.yaml 解析）" else "")
        if (targetDetail.isNotBlank()) {
            tooltipLines.add("当前目标：$targetDetail")
        }
        if (strategyText.isNotBlank()) {
            tooltipLines.add("同步策略：$strategyText")
        }
        when (level) {
            TargetStatusLevel.READY -> tooltipLines.add("状态：就绪，可扫描与增量同步（点击打开设置）")
            TargetStatusLevel.READ_ONLY -> tooltipLines.add("状态：只读文档源，仅支持对比与补丁预览（点击切换设置）")
            TargetStatusLevel.WARNING -> tooltipLines.add("不可同步原因：${syncDisabledReason ?: "缺少凭证或目标不可写"}（点击前往配置）")
            TargetStatusLevel.UNCONFIGURED -> tooltipLines.add("提示：${syncDisabledReason ?: "尚未配置文档源"}（点击前往配置）")
        }

        val bannerSummary = buildString {
            append("目标：$platformName")
            if (targetDetail.isNotBlank()) append(" · $targetDetail")
            if (strategyText.isNotBlank()) append(" · 策略：$strategyText")
            if (level == TargetStatusLevel.READ_ONLY) {
                append(" · 只读（仅预览）")
            } else if (!isSyncConfigured && !syncDisabledReason.isNullOrBlank()) {
                append(" · 不可同步：$syncDisabledReason")
            }
        }

        return TargetStatusInfo(
            level = level,
            badgeText = badgeText,
            tooltipText = tooltipLines.joinToString("\n"),
            bannerSummary = bannerSummary,
            platformKey = platformKey,
            platformName = platformName,
            isSyncable = isSyncConfigured,
            disabledReason = syncDisabledReason
        )
    }

    private fun resolveNumericId(overrideVal: String?, fallbackVal: String?): String? {
        val mapped = overrideVal?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        if (mapped != null) return mapped
        return fallbackVal?.trim()?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    private fun buildTargetDescriptor(
        state: DocSyncSettings.State,
        cliSourceType: String,
        rcSources: DocSyncSettings.Companion.RcDocSources?,
        platformKey: String,
        activeTarget: ResolvedTarget?,
        groupedMode: Boolean,
        groupedCount: Int
    ): String {
        val parts = mutableListOf<String>()
        if (cliSourceType == "config") {
            when (platformKey) {
                "apifox" -> rcSources?.apifoxProject?.takeIf { it.isNotBlank() }?.let { parts.add("项目 $it") }
                "postman" -> rcSources?.postmanCollection?.takeIf { it.isNotBlank() }?.let {
                    val displayCol = if (it.contains('/') || it.contains('\\')) compactFileName(it) else it
                    parts.add(displayCol)
                }
                "yapi" -> rcSources?.yapiUrl?.takeIf { it.isNotBlank() }?.let { parts.add(sanitizeDisplayUrl(it)) }
                "apipost" -> rcSources?.apipostProject?.takeIf { it.isNotBlank() }?.let { parts.add("项目 $it") }
                "spec" -> rcSources?.spec?.takeIf { it.isNotBlank() }?.let { parts.add(compactFileName(it)) }
                "spec_url" -> rcSources?.specUrl?.takeIf { it.isNotBlank() }?.let { parts.add(sanitizeDisplayUrl(it)) }
            }
            if (groupedMode && groupedCount > 0) {
                parts.add("按映射分组($groupedCount 模块)")
            } else {
                val folderOverride = activeTarget?.apifoxTargetFolderId?.trim().orEmpty()
                if (folderOverride.isNotBlank()) {
                    parts.add(folderOverride)
                } else {
                    parts.add(".docsyncrc.yaml")
                }
            }
            return parts.joinToString(" / ")
        }

        when (cliSourceType) {
            "apifox" -> {
                val proj = state.apifoxProjectId.trim()
                if (proj.isNotBlank()) parts.add("项目 $proj")
                if (groupedMode && groupedCount > 0) {
                    parts.add("按映射分组($groupedCount 模块)")
                } else {
                    val mod = resolveNumericId(activeTarget?.apifoxModuleId, state.apifoxModuleId)
                    val folder = activeTarget?.apifoxTargetFolderId?.trim().orEmpty().ifBlank { state.apifoxTargetFolderId.trim() }
                    if (!mod.isNullOrBlank()) parts.add("模块 $mod")
                    if (folder.isNotBlank()) parts.add(folder)
                }
            }
            "postman" -> {
                val col = state.postmanCollection.trim()
                if (col.isNotBlank()) {
                    val displayCol = if (col.contains('/') || col.contains('\\')) compactFileName(col) else col
                    parts.add(displayCol)
                }
                if (groupedMode && groupedCount > 0) {
                    parts.add("按映射分组($groupedCount 模块)")
                } else {
                    val folder = activeTarget?.apifoxTargetFolderId?.trim().orEmpty().ifBlank { state.postmanTargetFolder.trim() }
                    if (folder.isNotBlank()) parts.add(folder)
                }
            }
            "yapi" -> {
                val url = state.yapiUrl.trim()
                if (url.isNotBlank()) parts.add(sanitizeDisplayUrl(url))
                if (groupedMode && groupedCount > 0) {
                    parts.add("按映射分组($groupedCount 模块)")
                } else {
                    val proj = resolveNumericId(activeTarget?.apifoxModuleId, state.yapiProjectId)
                    val cat = activeTarget?.apifoxTargetFolderId?.trim().orEmpty().ifBlank { state.yapiCat.trim() }
                    if (!proj.isNullOrBlank()) parts.add("项目 $proj")
                    if (cat.isNotBlank()) parts.add(cat)
                }
            }
            "apipost" -> {
                val proj = state.apipostProjectId.trim()
                if (proj.isNotBlank()) parts.add("项目 $proj")
                if (groupedMode && groupedCount > 0) {
                    parts.add("按映射分组($groupedCount 模块)")
                } else {
                    val folder = activeTarget?.apifoxTargetFolderId?.trim().orEmpty().ifBlank { state.apipostTargetFolder.trim() }
                    if (folder.isNotBlank()) parts.add(folder)
                }
            }
            "spec" -> {
                val spec = state.specPath.trim()
                if (spec.isNotBlank()) parts.add(compactFileName(spec))
            }
            "spec_url" -> {
                val url = state.specUrl.trim()
                if (url.isNotBlank()) parts.add(sanitizeDisplayUrl(url))
            }
        }
        return parts.joinToString(" / ")
    }

    private fun buildStrategyDescriptor(state: DocSyncSettings.State, cliSourceType: String): String {
        return when (cliSourceType) {
            "config" -> "由 .docsyncrc.yaml 解析"
            "apifox" -> state.apifoxOverwriteBehavior.trim().ifBlank { "OVERWRITE_EXISTING" }
            "yapi" -> state.yapiMerge.trim().ifBlank { "good" }
            "apipost" -> state.apipostOverwriteBehavior.trim().ifBlank { "OVERWRITE_EXISTING" }
            "postman" -> "无损合并"
            "spec" -> "原位合并 (--apply)"
            else -> ""
        }
    }

    fun mappingColumnsForPlatform(platformKey: String): List<MappingColumnSpec> {
        return mappingColumnsForSource(platformKey, platformKey)
    }

    /**
     * Adapts module mapping columns to the actual CLI source mode.
     * In config mode, CLI ignores column 1 (module/subproject ID) and only forwards --target-folder-path (column 2)
     * for platforms that support folders, so inapplicable columns are disabled while preserving stored values.
     */
    fun mappingColumnsForSource(cliSourceType: String, activePlatformKey: String): List<MappingColumnSpec> {
        val normSource = cliSourceType.trim().lowercase()
        val normPlatform = activePlatformKey.trim().lowercase()
        if (normSource == "config") {
            val folderEnabled = normPlatform !in setOf("spec", "spec_url")
            return listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀"),
                MappingColumnSpec("模块 / 子项目 ID（config 模式不生效）", false, "config 模式由 .docsyncrc.yaml 决定，CLI 不透传此列（已保留历史值）"),
                if (folderEnabled) {
                    MappingColumnSpec("目标目录覆盖 (--target-folder-path，可选)", true, "config 模式下同步时透传为 --target-folder-path")
                } else {
                    MappingColumnSpec("目标目录（当前模式不适用）", false, "本地/远程 OpenAPI 模式不使用此列（已保留历史值）")
                },
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
        }
        return when (normPlatform) {
            "apifox" -> listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀（如 services/order）"),
                MappingColumnSpec("Apifox 模块 ID (纯数字，可选)", true, "覆盖默认的 Apifox 数字 Module ID"),
                MappingColumnSpec("Apifox 目标目录 (可选)", true, "覆盖默认的 Apifox 目录路径或数字 Folder ID"),
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
            "postman" -> listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀"),
                MappingColumnSpec("模块 ID（Postman 不适用）", false, "Postman 模式不使用此列，已保留历史值以便切换平台"),
                MappingColumnSpec("Postman 目标目录 (可选)", true, "覆盖默认的 Postman 嵌套 Folder 路径（以 / 分隔）"),
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
            "yapi" -> listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀"),
                MappingColumnSpec("YApi 子项目 ID (纯数字，可选)", true, "覆盖默认的 YApi 数字项目 ID"),
                MappingColumnSpec("YApi 目标分类 (可选)", true, "覆盖默认的 YApi 分类名称或数字 catid"),
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
            "apipost" -> listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀"),
                MappingColumnSpec("模块 ID（ApiPost 不适用）", false, "ApiPost 模式不使用此列，已保留历史值以便切换平台"),
                MappingColumnSpec("ApiPost 目标目录 (可选)", true, "覆盖默认的 ApiPost 目录名称"),
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
            "spec", "spec_url" -> listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀"),
                MappingColumnSpec("模块 ID（当前模式不适用）", false, "本地/远程 OpenAPI 模式不使用此列，已保留历史值"),
                MappingColumnSpec("目标目录（当前模式不适用）", false, "本地/远程 OpenAPI 模式不使用此列，已保留历史值"),
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
            else -> listOf(
                MappingColumnSpec("IDEA 模块名 / 目录前缀", true, "精确匹配 IDEA 模块名，或相对路径前缀"),
                MappingColumnSpec("模块 / 子项目 ID (可选)", true, "Apifox 模块 ID 或 YApi 子项目 ID"),
                MappingColumnSpec("目标目录 / 分类 (可选)", true, "目标平台目录或 YApi 分类"),
                MappingColumnSpec("源码目录覆盖 (可选)", true, "该模块独立扫描时的源码根目录路径")
            )
        }
    }

    private data class ParsedEndpointKey(
        val display: String,
        val method: String,
        val rawPath: String
    ) {
        val exactKey: String get() = "$method $rawPath"
        val templateKey: String get() = "$method ${rawPath.replace(TEMPLATE_PARAM_REGEX, "{}")}"
    }

    /**
     * Strictly validates patch coverage using 1-to-1 matching:
     * 1. Exact one-to-one consumption by (method, rawPath) (no trailing-slash collapsing).
     * 2. Remaining items may only match via unique unambiguous template parameter signature (e.g. {id} <-> {userId}).
     * 3. Any duplicates, missing endpoints, extra endpoints, or ambiguous template matches fail validation.
     */
    fun validatePatchCoverage(expectedEndpointKeys: List<String>, patchJson: String): PatchCoverageResult {
        val trimmed = patchJson.trim()
        if (trimmed.isEmpty()) {
            return PatchCoverageResult(false, expectedEndpointKeys, emptyList(), errorReason = "补丁输出为空")
        }
        val root = parseJsonObjectOrNull(trimmed)
            ?: return PatchCoverageResult(false, expectedEndpointKeys, emptyList(), errorReason = "补丁不是合法的 JSON 对象")

        val pathsEl = root.get("paths")
        if (pathsEl == null || !pathsEl.isJsonObject) {
            return PatchCoverageResult(false, expectedEndpointKeys, emptyList(), errorReason = "补丁缺少有效的 paths 对象")
        }

        val httpMethods = setOf("get", "post", "put", "delete", "patch", "head", "options", "trace")
        val remainingActual = mutableListOf<ParsedEndpointKey>()
        for ((pKey, pVal) in pathsEl.asJsonObject.entrySet()) {
            if (!pVal.isJsonObject) continue
            for ((mKey, mVal) in pVal.asJsonObject.entrySet()) {
                val lowerM = mKey.lowercase()
                if (lowerM in httpMethods && mVal.isJsonObject) {
                    val upM = lowerM.uppercase()
                    remainingActual.add(ParsedEndpointKey("$upM $pKey", upM, pKey))
                }
            }
        }

        val remainingExpected = mutableListOf<ParsedEndpointKey>()
        for (raw in expectedEndpointKeys) {
            val parts = raw.trim().split(Regex("\\s+"), limit = 2)
            val m = parts.getOrNull(0).orEmpty().uppercase()
            val p = parts.getOrNull(1).orEmpty()
            remainingExpected.add(ParsedEndpointKey(raw.trim(), m, p))
        }

        // Phase 1: exact 1-to-1 consumption by (method, rawPath)
        val afterExactExpected = mutableListOf<ParsedEndpointKey>()
        for (exp in remainingExpected) {
            val matchIdx = remainingActual.indexOfFirst { it.exactKey == exp.exactKey }
            if (matchIdx >= 0) {
                remainingActual.removeAt(matchIdx)
            } else {
                afterExactExpected.add(exp)
            }
        }

        // Phase 2: unique unambiguous template parameter matching (preserving trailing slashes)
        val expByTemplate = afterExactExpected.groupBy { it.templateKey }
        val actByTemplate = remainingActual.groupBy { it.templateKey }

        val finalMissing = mutableListOf<String>()
        val finalExtra = mutableListOf<String>()
        val ambiguous = mutableListOf<String>()
        val matchedTemplateKeys = hashSetOf<String>()

        for ((tplKey, expList) in expByTemplate) {
            val actList = actByTemplate[tplKey].orEmpty()
            if (expList.size == 1 && actList.size == 1 && tplKey.contains("{}")) {
                matchedTemplateKeys.add(tplKey)
            } else if (expList.isNotEmpty() && actList.isNotEmpty()) {
                ambiguous.add("$tplKey (期望 ${expList.size} 项，补丁 ${actList.size} 项)")
                finalMissing.addAll(expList.map { it.display })
                finalExtra.addAll(actList.map { it.display })
                matchedTemplateKeys.add(tplKey)
            } else {
                finalMissing.addAll(expList.map { it.display })
            }
        }

        for ((tplKey, actList) in actByTemplate) {
            if (tplKey !in matchedTemplateKeys) {
                finalExtra.addAll(actList.map { it.display })
            }
        }

        return PatchCoverageResult(
            validJson = true,
            missingEndpoints = finalMissing,
            extraEndpoints = finalExtra,
            ambiguousEndpoints = ambiguous,
            errorReason = null
        )
    }

    /**
     * Extracts a real, scope-matched OpenAPI 3.x JSON baseline for side-by-side diff ONLY when:
     * 1. The active doc source is a readable local OpenAPI 3.x JSON file (not Swagger 2.0 / YAML / remote).
     * 2. Both the local document and code-side patchJson parse cleanly and contain the exact method+path operation.
     * 3. Path-level shared parameters (if any) are included when safe; any external, nested, malformed, or unresolved $ref
     *    in pathItem, path-level parameters, or operation returns Unavailable cleanly.
     * Never guesses or fabricates remote contract JSON.
     */
    fun extractRealLocalJsonBaseline(
        state: DocSyncSettings.State,
        projectBasePath: String?,
        method: String,
        path: String,
        patchJson: String
    ): LocalBaselineResult {
        val platformKey = DocSyncSettings.activePlatformKey(state, projectBasePath)
        val platformName = DocSyncSettings.platformDisplayName(platformKey)
        if (platformKey != "spec") {
            return LocalBaselineResult.Unavailable(
                "当前文档源为 $platformName，插件无法离线取得远端单接口原始 JSON 基线；已展示真实漂移摘要与独立代码补丁视图。"
            )
        }

        val rawSpecPath = resolveEffectiveLocalSpecPath(state, projectBasePath)
        if (rawSpecPath.isBlank()) {
            return LocalBaselineResult.Unavailable("未配置本地 OpenAPI 文件路径，无法加载真实文档基线。")
        }

        val specFile = File(rawSpecPath).let { f ->
            if (f.isAbsolute || projectBasePath.isNullOrBlank()) f else File(projectBasePath, rawSpecPath)
        }
        if (!specFile.isFile || !specFile.canRead()) {
            return LocalBaselineResult.Unavailable("本地 OpenAPI 文件不存在或不可读（${specFile.name}），已回退为漂移摘要与代码补丁视图。")
        }

        val lowerName = specFile.name.lowercase()
        val rawSpecText = try {
            specFile.readText(StandardCharsets.UTF_8).trim()
        } catch (e: Exception) {
            return LocalBaselineResult.Unavailable("读取本地 OpenAPI 文件失败：${e.message}")
        }
        if (lowerName.endsWith(".yaml") || lowerName.endsWith(".yml") || !rawSpecText.startsWith("{")) {
            return LocalBaselineResult.Unavailable(
                "本地文档 ${specFile.name} 为非 JSON（如 YAML）格式，不做强行文本比对；已展示真实漂移摘要与独立代码补丁视图。"
            )
        }

        val docRoot = parseJsonObjectOrNull(rawSpecText)
            ?: return LocalBaselineResult.Unavailable("本地 OpenAPI JSON（${specFile.name}）不是有效 JSON 对象，已回退为漂移摘要与代码补丁视图。")

        val swaggerVer = docRoot.get("swagger")
        if (swaggerVer != null && !swaggerVer.isJsonNull) {
            return LocalBaselineResult.Unavailable(
                "本地文档 ${specFile.name} 为 Swagger 2.0 格式，与 OpenAPI 3.0.3 代码补丁命名空间不同，已展示真实漂移摘要与独立代码补丁视图。"
            )
        }

        val patchRoot = parseJsonObjectOrNull(patchJson.trim())
            ?: return LocalBaselineResult.Unavailable("代码侧补丁不是合法 OpenAPI JSON 对象，无法进行结构化左右对比。")

        val matchedDoc = findOperationNode(docRoot, path, method)
            ?: return LocalBaselineResult.Unavailable(
                "本地文档 ${specFile.name} 中未匹配到 $method $path（可能为文档缺失的新增接口或路径级引用），已展示漂移摘要与独立代码补丁视图。"
            )

        val matchedPatch = findOperationNode(patchRoot, path, method)
            ?: return LocalBaselineResult.Unavailable(
                "代码侧补丁中未匹配到 $method $path 的单接口片段，避免范围不一致的错位对比。"
            )

        if (matchedDoc.pathItem.has("\$ref") || matchedPatch.pathItem.has("\$ref")) {
            return LocalBaselineResult.Unavailable(
                "路径项包含路径级 \$ref 引用，无法安全展开同构对比；已展示真实漂移摘要与独立代码补丁视图。"
            )
        }

        val docFragment = buildSafeOpenApi3EndpointFragment(
            docRoot,
            matchedDoc.pathKey,
            method.lowercase(),
            matchedDoc.pathItem,
            matchedDoc.operation
        ) ?: return LocalBaselineResult.Unavailable(
            "本地文档 ${specFile.name} 中该接口或其路径级参数包含外部、多层嵌套或无法安全解析的 \$ref 引用，已展示真实漂移摘要与代码补丁视图。"
        )

        val patchFragment = buildSafeOpenApi3EndpointFragment(
            patchRoot,
            matchedPatch.pathKey,
            method.lowercase(),
            matchedPatch.pathItem,
            matchedPatch.operation
        ) ?: return LocalBaselineResult.Unavailable(
            "代码侧补丁中包含无法安全解析的 \$ref 引用，已展示真实漂移摘要与代码补丁视图。"
        )

        return LocalBaselineResult.MatchedJson(
            leftJson = PRETTY_GSON.toJson(docFragment),
            rightJson = PRETTY_GSON.toJson(patchFragment),
            leftTitle = "本地文档基线 (${specFile.name})",
            rightTitle = "代码侧补丁片段 (OpenAPI JSON)",
            sourceFileName = specFile.name
        )
    }

    private fun parseJsonObjectOrNull(raw: String): JsonObject? {
        if (raw.isEmpty()) return null
        return try {
            val el = JsonParser.parseString(raw)
            if (el != null && el.isJsonObject) el.asJsonObject else null
        } catch (_: Exception) {
            null
        }
    }

    private data class MatchedOperation(
        val pathKey: String,
        val pathItem: JsonObject,
        val operation: JsonObject
    )

    private fun resolveEffectiveLocalSpecPath(state: DocSyncSettings.State, projectBasePath: String?): String {
        val cliSource = DocSyncSettings.effectiveCliSourceType(state, projectBasePath)
        if (cliSource == "spec" && state.specPath.isNotBlank()) {
            return state.specPath.trim()
        }
        val rc = findRcFile(projectBasePath)?.let { DocSyncSettings.parseRcDocSources(it) }
        return rc?.spec?.trim().orEmpty()
    }

    private fun findRcFile(projectBasePath: String?): File? {
        if (projectBasePath.isNullOrBlank()) return null
        val yaml = File(projectBasePath, ".docsyncrc.yaml")
        if (yaml.isFile) return yaml
        val yml = File(projectBasePath, ".docsyncrc.yml")
        if (yml.isFile) return yml
        return null
    }

    private fun findOperationNode(root: JsonObject, targetPath: String, targetMethod: String): MatchedOperation? {
        val pathsEl = root.get("paths") ?: return null
        if (!pathsEl.isJsonObject) return null
        val pathsObj = pathsEl.asJsonObject
        val normMethod = targetMethod.trim().lowercase()

        val exactEl = pathsObj.get(targetPath)
        if (exactEl != null && exactEl.isJsonObject) {
            val pathItem = exactEl.asJsonObject
            val opEl = pathItem.get(normMethod)
            if (opEl != null && opEl.isJsonObject) {
                return MatchedOperation(targetPath, pathItem, opEl.asJsonObject)
            }
        }

        val normalizedTarget = normalizeApiPath(targetPath)
        for (entry in pathsObj.entrySet()) {
            if (!entry.value.isJsonObject) continue
            if (normalizeApiPath(entry.key) == normalizedTarget) {
                val pathItem = entry.value.asJsonObject
                val opEl = pathItem.get(normMethod)
                if (opEl != null && opEl.isJsonObject) {
                    return MatchedOperation(entry.key, pathItem, opEl.asJsonObject)
                }
            }
        }
        return null
    }

    private fun normalizeApiPath(p: String): String {
        val trimmed = p.trim()
        if (trimmed == "/") return "/"
        return trimmed.trimEnd('/').ifEmpty { "/" }
    }

    private fun decodeJsonPointerToken(token: String): String {
        return token.replace("~1", "/").replace("~0", "~")
    }

    private fun parseTopLevelOpenApi3SchemaRef(refStr: String): String? {
        if (!refStr.startsWith("#/components/schemas/")) return null
        val remainder = refStr.removePrefix("#/components/schemas/")
        if (remainder.isEmpty() || remainder.contains('/')) return null
        return decodeJsonPointerToken(remainder)
    }

    private fun buildSafeOpenApi3EndpointFragment(
        root: JsonObject,
        matchedPathKey: String,
        lowerMethod: String,
        sourcePathItem: JsonObject,
        operation: JsonObject
    ): JsonObject? {
        val collectedSchemas = linkedMapOf<String, JsonObject>()
        val visiting = hashSetOf<String>()

        fun resolveTopLevelSchema(schemaName: String): JsonObject? {
            val componentsEl = root.get("components") ?: return null
            if (!componentsEl.isJsonObject) return null
            val schemasEl = componentsEl.asJsonObject.get("schemas") ?: return null
            if (!schemasEl.isJsonObject) return null
            val targetEl = schemasEl.asJsonObject.get(schemaName) ?: return null
            if (!targetEl.isJsonObject) return null
            return targetEl.asJsonObject
        }

        fun collectRefs(node: JsonElement): Boolean {
            when {
                node.isJsonObject -> {
                    val obj = node.asJsonObject
                    val refEl = obj.get("\$ref")
                    if (refEl != null) {
                        if (!refEl.isJsonPrimitive || !refEl.asJsonPrimitive.isString) {
                            return false
                        }
                        val refStr = refEl.asString.trim()
                        val schemaName = parseTopLevelOpenApi3SchemaRef(refStr) ?: return false
                        if (!collectedSchemas.containsKey(schemaName) && visiting.add(schemaName)) {
                            val targetSchema = resolveTopLevelSchema(schemaName) ?: return false
                            collectedSchemas[schemaName] = targetSchema
                            if (!collectRefs(targetSchema)) return false
                        }
                    }
                    for (entry in obj.entrySet()) {
                        if (!collectRefs(entry.value)) return false
                    }
                }
                node.isJsonArray -> {
                    for (el in node.asJsonArray) {
                        if (!collectRefs(el)) return false
                    }
                }
            }
            return true
        }

        // Check path-level shared parameters if present
        var safePathParams: JsonArray? = null
        val paramsEl = sourcePathItem.get("parameters")
        if (paramsEl != null && !paramsEl.isJsonNull) {
            if (!paramsEl.isJsonArray) return null
            val arr = paramsEl.asJsonArray
            if (arr.size() > 0) {
                if (!collectRefs(arr)) return null
                safePathParams = arr
            }
        }

        if (!collectRefs(operation)) return null

        val result = JsonObject()
        val pathsObj = JsonObject()
        val pathItem = JsonObject()
        if (safePathParams != null) {
            pathItem.add("parameters", sortJsonElement(safePathParams))
        }
        pathItem.add(lowerMethod, sortJsonElement(operation))
        pathsObj.add(matchedPathKey, pathItem)
        result.add("paths", pathsObj)

        if (collectedSchemas.isNotEmpty()) {
            val componentsObj = JsonObject()
            val schemasObj = JsonObject()
            for (key in collectedSchemas.keys.sorted()) {
                schemasObj.add(key, sortJsonElement(collectedSchemas.getValue(key)))
            }
            componentsObj.add("schemas", schemasObj)
            result.add("components", componentsObj)
        }
        return result
    }

    private fun sortJsonElement(el: JsonElement): JsonElement {
        return when {
            el.isJsonObject -> {
                val sorted = JsonObject()
                val obj = el.asJsonObject
                for (key in obj.keySet().sorted()) {
                    sorted.add(key, sortJsonElement(obj.get(key)))
                }
                sorted
            }
            el.isJsonArray -> {
                val arr = JsonArray()
                for (item in el.asJsonArray) {
                    arr.add(sortJsonElement(item))
                }
                arr
            }
            else -> el.deepCopy()
        }
    }
}
