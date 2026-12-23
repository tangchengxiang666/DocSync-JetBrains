package com.docsync.jetbrains.spring

import com.docsync.jetbrains.DocSyncIcons
import com.docsync.jetbrains.cli.CliResult
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.http.DocSyncHttpScratchOpener
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.docsync.jetbrains.ui.DocSyncPlatformSupport
import com.docsync.jetbrains.ui.DocSyncToolWindowFactory
import com.docsync.jetbrains.ui.EditorPreviewSyncSupport
import com.docsync.jetbrains.ui.PatchPreviewDialog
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
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiIdentifier
import com.intellij.psi.PsiMethod
import com.intellij.ui.awt.RelativePoint
import java.awt.event.MouseEvent
import javax.swing.Icon

class SpringEndpointLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element !is PsiIdentifier) return null
        val method = element.parent as? PsiMethod ?: return null
        if (method.nameIdentifier != element) return null

        val endpoint = SpringEndpointResolver.resolve(method) ?: return null
        val platformName = DocSyncSettings.getInstance(element.project).activePlatformDisplayName()

        return LineMarkerInfo(
            element,
            element.textRange,
            DocSyncIcons.Logo,
            { "DocSync: ${endpoint.key} (点击检测漂移或同步到 $platformName)" },
            { mouseEvent, elt ->
                val (moduleName, relPath, controllerFile) = ApplicationManager.getApplication()
                    .runReadAction<Triple<String?, String?, String?>> {
                        extractElementLocation(elt)
                    }
                val target = DocSyncSettings.getInstance(elt.project).resolveTarget(moduleName, relPath)
                showActionPopup(mouseEvent, elt.project, endpoint, target, controllerFile, moduleName, relPath)
            },
            GutterIconRenderer.Alignment.LEFT,
            { "DocSync ${endpoint.key}" }
        )
    }

    private fun extractElementLocation(elt: PsiElement): Triple<String?, String?, String?> {
        val project = elt.project
        val moduleName = ModuleUtilCore.findModuleForPsiElement(elt)?.name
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
        return Triple(moduleName, relPath, filePath)
    }

    private fun showActionPopup(
        e: MouseEvent,
        project: Project,
        endpoint: SpringEndpoint,
        target: ResolvedTarget,
        controllerFile: String?,
        moduleName: String?,
        relPath: String?
    ) {
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured()
        val disabledReason = settings.syncDisabledReason()

        val actions = listOf(
            EndpointAction.SYNC_TARGET,
            EndpointAction.GENERATE_HTTP_REQUEST,
            EndpointAction.PREVIEW_PATCH,
            EndpointAction.CHECK_DRIFT,
            EndpointAction.OPEN_SETTINGS
        )
        val titleSuffix = target.matchedRule?.let { " [$it]" }.orEmpty()
        val step = object : BaseListPopupStep<EndpointAction>("DocSync · ${endpoint.key}$titleSuffix", actions) {
            override fun getTextFor(value: EndpointAction): String = when (value) {
                EndpointAction.SYNC_TARGET -> if (canSync) {
                    "同步当前接口到 $platformName"
                } else {
                    "同步当前接口到 $platformName（不可用：${disabledReason ?: "未配置"}）"
                }
                else -> value.label
            }

            override fun isSelectable(value: EndpointAction): Boolean =
                value != EndpointAction.SYNC_TARGET || canSync

            override fun getIconFor(value: EndpointAction): Icon = value.icon

            override fun onChosen(selectedValue: EndpointAction, finalChoice: Boolean): PopupStep<*>? {
                return doFinalStep {
                    when (selectedValue) {
                        EndpointAction.SYNC_TARGET -> syncSingleEndpoint(project, endpoint.key, target, controllerFile)
                        EndpointAction.GENERATE_HTTP_REQUEST -> DocSyncHttpScratchOpener.openForEndpoint(
                            project = project,
                            method = endpoint.httpMethod,
                            path = endpoint.path,
                            target = target,
                            fileFilter = controllerFile
                        )
                        EndpointAction.PREVIEW_PATCH -> EditorPreviewSyncSupport.previewAndGuardedSync(
                            project = project,
                            endpointKey = endpoint.key,
                            sourceFile = controllerFile,
                            moduleName = moduleName,
                            relativeFilePath = relPath
                        )
                        EndpointAction.CHECK_DRIFT -> checkProjectDrift(project, endpoint, target, controllerFile)
                        EndpointAction.OPEN_SETTINGS ->
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, "DocSync")
                    }
                }
            }
        }
        JBPopupFactory.getInstance().createListPopup(step).show(RelativePoint(e))
    }

    companion object {
        fun syncSingleEndpoint(
            project: Project,
            endpointKey: String,
            target: ResolvedTarget? = null,
            sourceFile: String? = null
        ) {
            DocSyncPlatformSupport.saveAllDocumentsNow()
            val platformName = DocSyncSettings.getInstance(project).activePlatformDisplayName()
            val ruleTag = target?.matchedRule?.let { "（模块映射: $it）" }.orEmpty()
            ProgressManager.getInstance().run(object : Task.Backgroundable(
                project,
                "DocSync: 正在同步 $endpointKey 到 $platformName$ruleTag...",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    indicator.text = "正在扫描源码并增量同步 $endpointKey 到 $platformName$ruleTag..."
                    val res = DocSyncCliRunner.runPatch(
                        project = project,
                        endpointFilter = endpointKey,
                        syncTarget = true,
                        dryRun = false,
                        target = target,
                        fileFilter = sourceFile
                    )
                    ApplicationManager.getApplication().invokeLater {
                        if (res.exitCode == 0) {
                            val detail = res.stderr.ifBlank { "已安全增量同步 $endpointKey$ruleTag 到 $platformName。" }
                            notify(project, "DocSync 同步成功", detail, NotificationType.INFORMATION)
                            DocSyncToolWindowFactory.appendOutput(project, "[SYNC OK] $endpointKey$ruleTag → $platformName\n$detail\n")
                        } else {
                            notifyCliError(project, "DocSync 同步失败", res)
                            val err = res.stderr.ifBlank { res.stdout }
                            DocSyncToolWindowFactory.appendOutput(project, "[SYNC FAILED] $endpointKey$ruleTag\n$err\n")
                        }
                    }
                }
            })
        }

        fun syncSingleEndpointToApifox(
            project: Project,
            endpoint: SpringEndpoint,
            target: ResolvedTarget? = null,
            controllerFile: String? = null
        ) {
            syncSingleEndpoint(project, endpoint.key, target, controllerFile)
        }

        private fun previewSingleEndpointPatch(
            project: Project,
            endpoint: SpringEndpoint,
            target: ResolvedTarget,
            controllerFile: String?
        ) {
            DocSyncPlatformSupport.saveAllDocumentsNow()
            val canSync = DocSyncSettings.getInstance(project).isSyncTargetConfigured()
            ProgressManager.getInstance().run(object : Task.Backgroundable(
                project,
                "DocSync: 正在生成 ${endpoint.key} OpenAPI 补丁...",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    val res = DocSyncCliRunner.runPatch(
                        project = project,
                        endpointFilter = endpoint.key,
                        syncTarget = false,
                        target = target,
                        fileFilter = controllerFile
                    )
                    ApplicationManager.getApplication().invokeLater {
                        if (res.exitCode == 0) {
                            PatchPreviewDialog(
                                project = project,
                                titleLabel = endpoint.key + (target.matchedRule?.let { " [$it]" }.orEmpty()),
                                patchJson = res.stdout,
                                onConfirmSync = if (canSync) {
                                    { syncSingleEndpoint(project, endpoint.key, target, controllerFile) }
                                } else {
                                    null
                                },
                                target = target,
                                expectedEndpoints = listOf(endpoint.key)
                            ).show()
                        } else {
                            notifyCliError(project, "DocSync 生成补丁失败", res)
                        }
                    }
                }
            })
        }

        private fun checkProjectDrift(
            project: Project,
            endpoint: SpringEndpoint,
            target: ResolvedTarget,
            controllerFile: String?
        ) {
            DocSyncPlatformSupport.saveAllDocumentsNow()
            ProgressManager.getInstance().run(object : Task.Backgroundable(
                project,
                "DocSync: 正在检测 ${endpoint.key} 漂移...",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    val res = DocSyncCliRunner.runCheck(project, target = target, fileFilter = controllerFile)
                    ApplicationManager.getApplication().invokeLater {
                        if (DocSyncCliRunner.isNotFoundError(res) || DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                            notifyCliError(project, "DocSync CLI 异常", res)
                        }
                        val content = buildString {
                            val ruleTag = target.matchedRule?.let { " [$it]" }.orEmpty()
                            appendLine("=== DocSync Check (${endpoint.key}$ruleTag) ===")
                            if (res.stdout.isNotBlank()) appendLine(res.stdout)
                            if (res.stderr.isNotBlank()) appendLine(res.stderr)
                        }
                        DocSyncToolWindowFactory.showOutput(project, content)
                    }
                }
            })
        }

        fun notifyCliError(project: Project, title: String, res: CliResult) {
            DocSyncPlatformSupport.notifyCliError(project, title, res)
        }

        private fun notify(project: Project, title: String, content: String, type: NotificationType) {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("DocSync Notifications")
                .createNotification(title, content, type)
                .notify(project)
        }
    }

    private enum class EndpointAction(val label: String, val icon: Icon) {
        SYNC_TARGET("同步当前接口", AllIcons.Actions.Upload),
        GENERATE_HTTP_REQUEST("生成 HTTP Client (.http) 调试请求", AllIcons.Actions.Execute),
        PREVIEW_PATCH("预览 OpenAPI 3.0.3 补丁", AllIcons.Actions.Preview),
        CHECK_DRIFT("检测接口漂移", AllIcons.Actions.Find),
        OPEN_SETTINGS("打开 DocSync 设置", AllIcons.General.Settings)
    }
}
