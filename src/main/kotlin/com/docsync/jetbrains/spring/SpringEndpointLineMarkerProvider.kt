package com.docsync.jetbrains.spring

import com.docsync.jetbrains.DocSyncIcons
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.ui.DocSyncToolWindowFactory
import com.docsync.jetbrains.ui.PatchPreviewDialog
import com.intellij.codeInsight.daemon.LineMarkerInfo
import com.intellij.codeInsight.daemon.LineMarkerProvider
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.markup.GutterIconRenderer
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

class SpringEndpointLineMarkerProvider : LineMarkerProvider {

    override fun getLineMarkerInfo(element: PsiElement): LineMarkerInfo<*>? {
        if (element !is PsiIdentifier) return null
        val method = element.parent as? PsiMethod ?: return null
        if (method.nameIdentifier != element) return null

        val endpoint = SpringEndpointResolver.resolve(method) ?: return null

        return LineMarkerInfo(
            element,
            element.textRange,
            DocSyncIcons.Logo,
            { "DocSync: ${endpoint.key} (点击检测漂移或同步到 Apifox)" },
            { mouseEvent, elt -> showActionPopup(mouseEvent, elt.project, endpoint) },
            GutterIconRenderer.Alignment.LEFT,
            { "DocSync ${endpoint.key}" }
        )
    }

    private fun showActionPopup(e: MouseEvent, project: Project, endpoint: SpringEndpoint) {
        val actions = listOf(
            EndpointAction.SYNC_APIFOX,
            EndpointAction.PREVIEW_PATCH,
            EndpointAction.CHECK_DRIFT,
            EndpointAction.OPEN_SETTINGS
        )
        val step = object : BaseListPopupStep<EndpointAction>("DocSync · ${endpoint.key}", actions) {
            override fun getTextFor(value: EndpointAction): String = value.label
            override fun onChosen(selectedValue: EndpointAction, finalChoice: Boolean): PopupStep<*>? {
                return doFinalStep {
                    when (selectedValue) {
                        EndpointAction.SYNC_APIFOX -> syncSingleEndpointToApifox(project, endpoint)
                        EndpointAction.PREVIEW_PATCH -> previewSingleEndpointPatch(project, endpoint)
                        EndpointAction.CHECK_DRIFT -> checkProjectDrift(project, endpoint)
                        EndpointAction.OPEN_SETTINGS ->
                            ShowSettingsUtil.getInstance().showSettingsDialog(project, "DocSync")
                    }
                }
            }
        }
        JBPopupFactory.getInstance().createListPopup(step).show(RelativePoint(e))
    }

    companion object {
        fun syncSingleEndpointToApifox(project: Project, endpoint: SpringEndpoint) {
            ProgressManager.getInstance().run(object : Task.Backgroundable(
                project,
                "DocSync: 正在同步 ${endpoint.key} 到 Apifox...",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    indicator.text = "正在扫描源码并增量同步 ${endpoint.key}..."
                    val res = DocSyncCliRunner.runPatch(
                        project = project,
                        endpointFilter = endpoint.key,
                        syncApifox = true,
                        dryRun = false
                    )
                    ApplicationManager.getApplication().invokeLater {
                        if (res.exitCode == 0) {
                            val detail = res.stderr.ifBlank { "已安全增量同步 ${endpoint.key}（含字段说明与共享数据模型）到 Apifox。" }
                            notify(project, "DocSync 同步成功", detail, NotificationType.INFORMATION)
                            DocSyncToolWindowFactory.appendOutput(project, "[SYNC OK] ${endpoint.key}\n$detail\n")
                        } else {
                            val err = res.stderr.ifBlank { res.stdout }.ifBlank { "未知错误，请检查 Settings → Tools → DocSync 配置" }
                            notify(project, "DocSync 同步失败", err, NotificationType.ERROR)
                            DocSyncToolWindowFactory.appendOutput(project, "[SYNC FAILED] ${endpoint.key}\n$err\n")
                        }
                    }
                }
            })
        }

        private fun previewSingleEndpointPatch(project: Project, endpoint: SpringEndpoint) {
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
                        syncApifox = false
                    )
                    ApplicationManager.getApplication().invokeLater {
                        if (res.exitCode == 0) {
                            PatchPreviewDialog(project, endpoint, res.stdout).show()
                        } else {
                            val err = res.stderr.ifBlank { res.stdout }
                            notify(project, "DocSync 生成补丁失败", err, NotificationType.ERROR)
                        }
                    }
                }
            })
        }

        private fun checkProjectDrift(project: Project, endpoint: SpringEndpoint) {
            ProgressManager.getInstance().run(object : Task.Backgroundable(
                project,
                "DocSync: 正在检测 ${endpoint.key} 漂移...",
                true
            ) {
                override fun run(indicator: ProgressIndicator) {
                    indicator.isIndeterminate = true
                    val res = DocSyncCliRunner.runCheck(project)
                    ApplicationManager.getApplication().invokeLater {
                        val content = buildString {
                            appendLine("=== DocSync Check (${endpoint.key}) ===")
                            if (res.stdout.isNotBlank()) appendLine(res.stdout)
                            if (res.stderr.isNotBlank()) appendLine(res.stderr)
                        }
                        DocSyncToolWindowFactory.showOutput(project, content)
                    }
                }
            })
        }

        private fun notify(project: Project, title: String, content: String, type: NotificationType) {
            NotificationGroupManager.getInstance()
                .getNotificationGroup("DocSync Notifications")
                .createNotification(title, content, type)
                .notify(project)
        }
    }

    private enum class EndpointAction(val label: String) {
        SYNC_APIFOX("⚡ 同步当前接口到 Apifox (Sync to Apifox)"),
        PREVIEW_PATCH("📄 预览 OpenAPI 3.0.3 补丁 (Preview Patch)"),
        CHECK_DRIFT("🔍 检测接口漂移 (Check Drift)"),
        OPEN_SETTINGS("⚙ 打开 DocSync 设置 (Settings)")
    }
}
