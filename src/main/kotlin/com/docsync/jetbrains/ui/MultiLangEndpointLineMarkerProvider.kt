package com.docsync.jetbrains.ui

import com.docsync.jetbrains.DocSyncIcons
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.http.DocSyncHttpScratchOpener
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.markup.GutterIconRenderer
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.TextRange
import com.intellij.psi.PsiElement
import com.intellij.ui.awt.RelativePoint
import java.awt.event.MouseEvent
import javax.swing.Icon

/**
 * Lightweight, zero-extra-dependency Gutter icon provider for Kotlin (Spring Boot .kt),
 * GoLand (Gin .go), PyCharm (FastAPI / Flask .py), WebStorm (NestJS / Express .ts/.js),
 * and Rider (ASP.NET Core .cs).
 * Java / Spring Boot (.java) is handled by SpringEndpointLineMarkerProvider via optional Java PSI.
 */
class MultiLangEndpointLineMarkerProvider : LineMarkerProvider {

    private data class DetectedRoute(
        val method: String,
        val path: String
    ) {
        val key: String get() = "$method $path"
    }

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element.firstChild != null) return null
        val text = element.text
        if (text.isNullOrBlank()) return null

        val psiFile = element.containingFile ?: return null
        val fileName = psiFile.name.lowercase()
        val lang = when {
            fileName.endsWith(".kt") -> "kt"
            fileName.endsWith(".go") -> "go"
            fileName.endsWith(".py") -> "py"
            fileName.endsWith(".ts") -> "ts"
            fileName.endsWith(".js") || fileName.endsWith(".mjs") || fileName.endsWith(".cjs") -> "js"
            fileName.endsWith(".cs") -> "cs"
            else -> return null
        }

        val doc = psiFile.viewProvider.document ?: return null
        val offset = element.textRange?.startOffset ?: return null
        if (offset < 0 || offset >= doc.textLength) return null

        val lineNum = doc.getLineNumber(offset)
        val lineStart = doc.getLineStartOffset(lineNum)
        if (offset > lineStart && doc.getText(TextRange(lineStart, offset)).isNotBlank()) {
            return null
        }
        val lineEnd = doc.getLineEndOffset(lineNum)
        val lineText = doc.getText(TextRange(lineStart, lineEnd)).trim()
        if (lineText.isEmpty()) return null

        val route = detectRoute(lang, lineText, doc.charsSequence, lineStart) ?: return null
        val platformName = DocSyncSettings.getInstance(element.project).activePlatformDisplayName()

        return LineMarkerInfo(
            element,
            element.textRange,
            DocSyncIcons.Logo,
            { "DocSync: ${route.key} (点击检测漂移或同步到 $platformName)" },
            { mouseEvent, elt ->
                val (moduleName, relPath, sourceFile) = ApplicationManager.getApplication()
                    .runReadAction<Triple<String?, String?, String?>> {
                        extractElementLocation(elt)
                    }
                val target = DocSyncSettings.getInstance(elt.project).resolveTarget(moduleName, relPath)
                showPopup(mouseEvent, elt.project, route, target, sourceFile, moduleName, relPath)
            },
            GutterIconRenderer.Alignment.LEFT,
            { "DocSync ${route.key}" }
        )
    }

    private fun detectRoute(lang: String, line: String, fullText: CharSequence, lineStart: Int): DetectedRoute? {
        return when (lang) {
            "kt" -> detectKotlinSpringRoute(line, fullText, lineStart)
            "go" -> detectGinRoute(line, fullText, lineStart)
            "py" -> detectPythonRoute(line)
            "ts" -> detectNestRoute(line, fullText, lineStart) ?: detectExpressRoute(line)
            "js" -> detectExpressRoute(line)
            "cs" -> detectAspNetRoute(line, fullText, lineStart)
            else -> null
        }
    }

    private fun detectKotlinSpringRoute(line: String, fullText: CharSequence, lineStart: Int): DetectedRoute? {
        val m = KT_SPRING_MAPPING_REGEX.find(line) ?: return null
        val kind = m.groupValues[1]
        val args = m.groupValues[2]
        // Avoid matching class-level @RequestMapping directly above `class ...`
        if (kind == "Request" && isClassLevelMapping(fullText, lineStart)) {
            return null
        }
        val method = when (kind) {
            "Get" -> "GET"
            "Post" -> "POST"
            "Put" -> "PUT"
            "Delete" -> "DELETE"
            "Patch" -> "PATCH"
            "Request" -> {
                val mm = KT_REQUEST_METHOD_REGEX.find(args)
                mm?.groupValues?.get(1)?.uppercase() ?: "GET"
            }
            else -> return null
        }
        val subPath = extractFirstQuotedValue(args)
        val prefix = findNearestKotlinClassMappingPrefix(fullText, lineStart)
        return DetectedRoute(method, joinPaths(prefix, subPath))
    }

    private fun isClassLevelMapping(fullText: CharSequence, lineStart: Int): Boolean {
        val windowEnd = (lineStart + 250).coerceAtMost(fullText.length)
        val lookahead = fullText.subSequence(lineStart, windowEnd).toString()
        val lines = lookahead.lines().drop(1).take(4)
        for (nextLine in lines) {
            val trimmed = nextLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("@")) continue
            return trimmed.contains(Regex("""\bclass\s+[A-Za-z_][A-Za-z0-9_]*"""))
        }
        return false
    }

    private fun findNearestKotlinClassMappingPrefix(fullText: CharSequence, beforeOffset: Int): String {
        val searchWindowStart = (beforeOffset - 6000).coerceAtLeast(0)
        val snippet = fullText.subSequence(searchWindowStart, beforeOffset)
        val matches = KT_CLASS_MAPPING_REGEX.findAll(snippet).toList()
        val last = matches.lastOrNull() ?: return ""
        return extractFirstQuotedValue(last.groupValues[1])
    }

    private fun detectGinRoute(line: String, fullText: CharSequence, lineStart: Int): DetectedRoute? {
        val m = GIN_ROUTE_REGEX.find(line) ?: return null
        val receiver = m.groupValues[1]
        val method = m.groupValues[2].uppercase()
        val rawPath = m.groupValues[3]
        val prefix = findNearestGinGroupPrefix(fullText, lineStart, receiver)
        return DetectedRoute(method, joinPaths(prefix, rawPath))
    }

    private fun findNearestGinGroupPrefix(fullText: CharSequence, beforeOffset: Int, receiver: String): String {
        if (receiver.isBlank()) return ""
        val searchWindowStart = (beforeOffset - 4000).coerceAtLeast(0)
        val snippet = fullText.subSequence(searchWindowStart, beforeOffset)
        val groupRegex = Regex("""\b${Regex.escape(receiver)}\s*:?=\s*[A-Za-z0-9_]+\.Group\s*\(\s*["']([^"']+)["']""")
        val lastMatch = groupRegex.findAll(snippet).lastOrNull() ?: return ""
        return lastMatch.groupValues[1]
    }

    private fun detectPythonRoute(line: String): DetectedRoute? {
        FASTAPI_ROUTE_REGEX.find(line)?.let { m ->
            val method = m.groupValues[1].uppercase()
            val rawPath = m.groupValues[2]
            return DetectedRoute(method, normalizePath(rawPath))
        }
        FLASK_ROUTE_REGEX.find(line)?.let { m ->
            val rawPath = m.groupValues[1]
            val rest = m.groupValues[2]
            val methodsMatch = FLASK_METHODS_REGEX.find(rest)
            val method = methodsMatch?.groupValues?.get(1)?.uppercase() ?: "GET"
            return DetectedRoute(method, normalizePath(rawPath))
        }
        return null
    }

    private fun detectNestRoute(line: String, fullText: CharSequence, lineStart: Int): DetectedRoute? {
        val m = NEST_ROUTE_REGEX.find(line) ?: return null
        val method = m.groupValues[1].uppercase()
        val subPath = m.groupValues[2]
        val prefix = findNearestNestControllerPrefix(fullText, lineStart)
        return DetectedRoute(method, joinPaths(prefix, subPath))
    }

    private fun detectExpressRoute(line: String): DetectedRoute? {
        val m = EXPRESS_ROUTE_REGEX.find(line) ?: return null
        val method = m.groupValues[1].uppercase()
        val rawPath = m.groupValues[2]
        return DetectedRoute(method, normalizePath(rawPath))
    }

    private fun detectAspNetRoute(line: String, fullText: CharSequence, lineStart: Int): DetectedRoute? {
        val m = ASPNET_HTTP_REGEX.find(line) ?: return null
        val method = m.groupValues[1].uppercase()
        val subPath = m.groupValues[2]
        val prefix = findNearestAspNetControllerPrefix(fullText, lineStart)
        return DetectedRoute(method, joinPaths(prefix, subPath))
    }

    private fun findNearestAspNetControllerPrefix(fullText: CharSequence, beforeOffset: Int): String {
        val searchWindowStart = (beforeOffset - 6000).coerceAtLeast(0)
        val snippet = fullText.subSequence(searchWindowStart, beforeOffset)
        val routeMatch = ASPNET_ROUTE_REGEX.findAll(snippet).lastOrNull() ?: return ""
        var prefix = routeMatch.groupValues[1]
        if (prefix.contains("[controller]", ignoreCase = true)) {
            val classMatch = ASPNET_CLASS_REGEX.findAll(snippet).lastOrNull()
            val ctrlName = classMatch?.groupValues?.get(1)
                ?.removeSuffix("Controller")
                ?.lowercase()
                .orEmpty()
            if (ctrlName.isNotEmpty()) {
                prefix = prefix.replace("[controller]", ctrlName, ignoreCase = true)
            }
        }
        return prefix
    }

    private fun extractFirstQuotedValue(args: String): String {
        val m = QUOTED_STRING_REGEX.find(args) ?: return ""
        return m.groupValues[1]
    }

    private fun findNearestNestControllerPrefix(fullText: CharSequence, beforeOffset: Int): String {
        val searchWindowStart = (beforeOffset - 4000).coerceAtLeast(0)
        val snippet = fullText.subSequence(searchWindowStart, beforeOffset)
        val lastMatch = NEST_CTRL_REGEX.findAll(snippet).lastOrNull() ?: return ""
        return lastMatch.groupValues[1]
    }

    private fun joinPaths(prefix: String, sub: String): String {
        val p = prefix.trim().trim('/')
        val s = sub.trim().trim('/')
        val combined = when {
            p.isEmpty() && s.isEmpty() -> "/"
            p.isEmpty() -> "/$s"
            s.isEmpty() -> "/$p"
            else -> "/$p/$s"
        }
        return normalizePath(combined)
    }

    private fun normalizePath(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return "/"
        // Convert :id style (Gin / NestJS) to {id} for OpenAPI matching
        val normalized = trimmed.replace(COLON_PARAM_REGEX, "{$1}")
        return if (normalized.startsWith("/")) normalized else "/$normalized"
    }

    private fun extractElementLocation(elt: PsiElement): Triple<String?, String?, String?> {
        val project = elt.project
        val modName = ModuleUtilCore.findModuleForPsiElement(elt)?.name
        val filePath = elt.containingFile?.virtualFile?.path
        val basePath = project.basePath?.replace('\\', '/')?.trimEnd('/')
        val relPath = if (!filePath.isNullOrBlank() && !basePath.isNullOrBlank()) {
            val normFile = filePath.replace('\\', '/')
            if (normFile.startsWith("$basePath/", ignoreCase = true)) {
                normFile.substring(basePath.length + 1)
            } else {
                normFile
            }
        } else {
            filePath
        }
        return Triple(modName, relPath, filePath)
    }

    private fun showPopup(
        e: MouseEvent,
        project: Project,
        route: DetectedRoute,
        target: ResolvedTarget,
        sourceFile: String?,
        moduleName: String?,
        relPath: String?
    ) {
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured()
        val disabledReason = settings.syncDisabledReason()

        val actions = listOf(
            RouteAction.SYNC_TARGET,
            RouteAction.GENERATE_HTTP_REQUEST,
            RouteAction.PREVIEW_PATCH,
            RouteAction.CHECK_DRIFT,
            RouteAction.OPEN_SETTINGS
        )
        val titleSuffix = target.matchedRule?.let { " [$it]" }.orEmpty()
        val step = object : BaseListPopupStep<RouteAction>("DocSync · ${route.key}$titleSuffix", actions) {
            override fun getTextFor(value: RouteAction): String = when (value) {
                RouteAction.SYNC_TARGET -> if (canSync) {
                    "同步当前接口到 $platformName"
                } else {
                    "同步当前接口到 $platformName（不可用：${disabledReason ?: "未配置"}）"
                }
                else -> value.label
            }

            override fun isSelectable(value: RouteAction): Boolean =
                value != RouteAction.SYNC_TARGET || canSync

            override fun getIconFor(value: RouteAction): Icon = value.icon

            override fun onChosen(selectedValue: RouteAction, finalChoice: Boolean): PopupStep<*>? {
                return doFinalStep {
                    when (selectedValue) {
                        RouteAction.SYNC_TARGET -> syncRoute(project, route, target, sourceFile)
                        RouteAction.GENERATE_HTTP_REQUEST -> DocSyncHttpScratchOpener.openForEndpoint(
                            project = project,
                            method = route.method,
                            path = route.path,
                            target = target,
                            fileFilter = sourceFile
                        )
                        RouteAction.PREVIEW_PATCH -> EditorPreviewSyncSupport.previewAndGuardedSync(
                            project = project,
                            endpointKey = route.key,
                            sourceFile = sourceFile,
                            moduleName = moduleName,
                            relativeFilePath = relPath
                        )
                        RouteAction.CHECK_DRIFT -> checkRoute(project, route, target, sourceFile)
                        RouteAction.OPEN_SETTINGS ->
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, "DocSync")
                    }
                }
            }
        }
        JBPopupFactory.getInstance().createListPopup(step).show(RelativePoint(e))
    }

    private fun syncRoute(project: Project, route: DetectedRoute, target: ResolvedTarget, sourceFile: String?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val platformName = DocSyncSettings.getInstance(project).activePlatformDisplayName()
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在同步 ${route.key} 到 $platformName...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = route.key,
                    syncTarget = true,
                    dryRun = false,
                    target = target,
                    fileFilter = sourceFile
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        val detail = res.stderr.ifBlank { "已安全增量同步 ${route.key} 到 $platformName。" }
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification("DocSync 同步成功", detail, NotificationType.INFORMATION)
                            .notify(project)
                        DocSyncToolWindowFactory.appendOutput(project, "[SYNC OK] ${route.key} → $platformName\n$detail\n")
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 同步失败", res)
                    }
                }
            }
        })
    }

    private fun previewRoute(project: Project, route: DetectedRoute, target: ResolvedTarget, sourceFile: String?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val canSync = DocSyncSettings.getInstance(project).isSyncTargetConfigured()
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在生成 ${route.key} OpenAPI 补丁...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = route.key,
                    syncTarget = false,
                    target = target,
                    fileFilter = sourceFile
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        PatchPreviewDialog(
                            project = project,
                            titleLabel = route.key,
                            patchJson = res.stdout,
                            onConfirmSync = if (canSync) {
                                { syncRoute(project, route, target, sourceFile) }
                            } else {
                                null
                            },
                            target = target,
                            expectedEndpoints = listOf(route.key)
                        ).show()
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 生成补丁失败", res)
                    }
                }
            }
        })
    }

    private fun checkRoute(project: Project, route: DetectedRoute, target: ResolvedTarget, sourceFile: String?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在检测 ${route.key} 漂移...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runCheck(project, target = target, fileFilter = sourceFile)
                ApplicationManager.getApplication().invokeLater {
                    if (DocSyncCliRunner.isNotFoundError(res) || DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync CLI 异常", res)
                    }
                    val content = buildString {
                        appendLine("=== DocSync Check (${route.key}) ===")
                        if (res.stdout.isNotBlank()) appendLine(res.stdout)
                        if (res.stderr.isNotBlank()) appendLine(res.stderr)
                    }
                    DocSyncToolWindowFactory.showOutput(project, content)
                }
            }
        })
    }

    private enum class RouteAction(val label: String, val icon: Icon) {
        SYNC_TARGET("同步当前接口", AllIcons.Actions.Upload),
        GENERATE_HTTP_REQUEST("生成 HTTP Client (.http) 调试请求", AllIcons.Actions.Execute),
        PREVIEW_PATCH("预览 OpenAPI 3.0.3 补丁", AllIcons.Actions.Preview),
        CHECK_DRIFT("检测接口漂移", AllIcons.Actions.Find),
        OPEN_SETTINGS("打开 DocSync 设置", AllIcons.General.Settings)
    }

    companion object {
        private val GIN_ROUTE_REGEX = Regex("""([A-Za-z0-9_]+)\.(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\s*\(\s*["']([^"']+)["']""")
        private val FASTAPI_ROUTE_REGEX = Regex("""^@[A-Za-z0-9_]+\.(get|post|put|delete|patch|options|head)\s*\(\s*["']([^"']+)["']""")
        private val FLASK_ROUTE_REGEX = Regex("""^@[A-Za-z0-9_]+\.route\s*\(\s*["']([^"']+)["'](.*)\)""")
        private val FLASK_METHODS_REGEX = Regex("""methods\s*=\s*[\[(]\s*["'](GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)["']""", RegexOption.IGNORE_CASE)
        private val NEST_ROUTE_REGEX = Regex("""^@(Get|Post|Put|Delete|Patch|Options|Head)\s*\(\s*(?:["']([^"']*)["'])?\s*\)""")
        private val NEST_CTRL_REGEX = Regex("""@Controller\s*\(\s*["']([^"']*)["']\s*\)""")
        private val EXPRESS_ROUTE_REGEX = Regex("""^[A-Za-z0-9_]+\.(get|post|put|delete|patch|head|options)\s*\(\s*["']([^"']+)["']\s*,""")
        private val KT_SPRING_MAPPING_REGEX = Regex("""^@(Get|Post|Put|Delete|Patch|Request)Mapping\s*(?:\(([^)]*)\))?""")
        private val KT_REQUEST_METHOD_REGEX = Regex("""RequestMethod\.(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)""")
        private val KT_CLASS_MAPPING_REGEX = Regex("""@RequestMapping\s*\(([^)]*)\)\s*(?:@[A-Za-z0-9_]+(?:\([^)]*\))?\s*)*class\s+""")
        private val ASPNET_HTTP_REGEX = Regex("""^\[Http(Get|Post|Put|Delete|Patch|Head|Options)(?:\s*\(\s*"([^"]*)"\s*\))?\s*]""")
        private val ASPNET_ROUTE_REGEX = Regex("""\[Route\s*\(\s*"([^"]*)"\s*\)\s*]""")
        private val ASPNET_CLASS_REGEX = Regex("""class\s+([A-Za-z_][A-Za-z0-9_]*)""")
        private val QUOTED_STRING_REGEX = Regex("""["']([^"']*)["']""")
        private val COLON_PARAM_REGEX = Regex(""":([A-Za-z_][A-Za-z0-9_]*)""")
    }
}
