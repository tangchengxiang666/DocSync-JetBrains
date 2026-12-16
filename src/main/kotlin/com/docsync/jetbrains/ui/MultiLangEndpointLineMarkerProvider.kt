package com.docsync.jetbrains.ui

import com.docsync.jetbrains.DocSyncIcons
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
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

/**
 * Lightweight, zero-extra-dependency Gutter icon provider for GoLand (Gin .go),
 * PyCharm (FastAPI .py), and WebStorm (NestJS .ts).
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
            fileName.endsWith(".go") -> "go"
            fileName.endsWith(".py") -> "py"
            fileName.endsWith(".ts") -> "ts"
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

        return LineMarkerInfo(
            element,
            element.textRange,
            DocSyncIcons.Logo,
            { "DocSync: ${route.key} (点击检测漂移或同步到 Apifox)" },
            { mouseEvent, elt ->
                val (target, sourceFile) = ApplicationManager.getApplication().runReadAction<Pair<ResolvedTarget, String?>> {
                    resolveTarget(elt) to elt.containingFile?.virtualFile?.path
                }
                showPopup(mouseEvent, elt.project, route, target, sourceFile)
            },
            GutterIconRenderer.Alignment.LEFT,
            { "DocSync ${route.key}" }
        )
    }

    private fun detectRoute(lang: String, line: String, fullText: CharSequence, lineStart: Int): DetectedRoute? {
        return when (lang) {
            "go" -> {
                val m = GIN_ROUTE_REGEX.find(line) ?: return null
                val method = m.groupValues[1].uppercase()
                val rawPath = m.groupValues[2]
                DetectedRoute(method, normalizePath(rawPath))
            }
            "py" -> {
                val m = FASTAPI_ROUTE_REGEX.find(line) ?: return null
                val method = m.groupValues[1].uppercase()
                val rawPath = m.groupValues[2]
                DetectedRoute(method, normalizePath(rawPath))
            }
            "ts" -> {
                val m = NEST_ROUTE_REGEX.find(line) ?: return null
                val method = m.groupValues[1].uppercase()
                val subPath = m.groupValues[2]
                val prefix = findNearestNestControllerPrefix(fullText, lineStart)
                DetectedRoute(method, joinPaths(prefix, subPath))
            }
            else -> null
        }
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

    private fun resolveTarget(elt: PsiElement): ResolvedTarget {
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
        return DocSyncSettings.getInstance(project).resolveTarget(modName, relPath)
    }

    private fun showPopup(
        e: MouseEvent,
        project: Project,
        route: DetectedRoute,
        target: ResolvedTarget,
        sourceFile: String?
    ) {
        val actions = listOf(
            RouteAction.SYNC_APIFOX,
            RouteAction.PREVIEW_PATCH,
            RouteAction.CHECK_DRIFT,
            RouteAction.OPEN_SETTINGS
        )
        val titleSuffix = target.matchedRule?.let { " [$it]" }.orEmpty()
        val step = object : BaseListPopupStep<RouteAction>("DocSync · ${route.key}$titleSuffix", actions) {
            override fun getTextFor(value: RouteAction): String = value.label
            override fun onChosen(selectedValue: RouteAction, finalChoice: Boolean): PopupStep<*>? {
                return doFinalStep {
                    when (selectedValue) {
                        RouteAction.SYNC_APIFOX -> syncRoute(project, route, target, sourceFile)
                        RouteAction.PREVIEW_PATCH -> previewRoute(project, route, target, sourceFile)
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
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在同步 ${route.key} 到 Apifox...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = route.key,
                    syncApifox = true,
                    dryRun = false,
                    target = target,
                    fileFilter = sourceFile
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        val detail = res.stderr.ifBlank { "已安全增量同步 ${route.key} 到 Apifox。" }
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification("DocSync 同步成功", detail, NotificationType.INFORMATION)
                            .notify(project)
                        DocSyncToolWindowFactory.appendOutput(project, "[SYNC OK] ${route.key}\n$detail\n")
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 同步失败", res)
                    }
                }
            }
        })
    }

    private fun previewRoute(project: Project, route: DetectedRoute, target: ResolvedTarget, sourceFile: String?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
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
                    syncApifox = false,
                    target = target,
                    fileFilter = sourceFile
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        PatchPreviewDialog(
                            project = project,
                            titleLabel = route.key,
                            patchJson = res.stdout,
                            onConfirmSync = { syncRoute(project, route, target, sourceFile) }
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

    private enum class RouteAction(val label: String) {
        SYNC_APIFOX("⚡ 同步当前接口到 Apifox (Sync to Apifox)"),
        PREVIEW_PATCH("📄 预览 OpenAPI 3.0.3 补丁 (Preview Patch)"),
        CHECK_DRIFT("🔍 检测接口漂移 (Check Drift)"),
        OPEN_SETTINGS("⚙ 打开 DocSync 设置 (Settings)")
    }

    companion object {
        private val GIN_ROUTE_REGEX = Regex("""\.(GET|POST|PUT|DELETE|PATCH|HEAD|OPTIONS)\s*\(\s*["']([^"']+)["']""")
        private val FASTAPI_ROUTE_REGEX = Regex("""^@[A-Za-z0-9_]+\.(get|post|put|delete|patch|options|head)\s*\(\s*["']([^"']+)["']""")
        private val NEST_ROUTE_REGEX = Regex("""^@(Get|Post|Put|Delete|Patch|Options|Head)\s*\(\s*(?:["']([^"']*)["'])?\s*\)""")
        private val NEST_CTRL_REGEX = Regex("""@Controller\s*\(\s*["']([^"']*)["']\s*\)""")
        private val COLON_PARAM_REGEX = Regex(""":([A-Za-z_][A-Za-z0-9_]*)""")
    }
}
