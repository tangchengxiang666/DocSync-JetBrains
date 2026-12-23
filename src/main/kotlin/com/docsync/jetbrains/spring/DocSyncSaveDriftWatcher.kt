package com.docsync.jetbrains.spring

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.DriftReport
import com.docsync.jetbrains.cli.DriftReportParser
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.ui.DocSyncPlatformSupport
import com.docsync.jetbrains.ui.DocSyncToolWindowFactory
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.Service
import com.intellij.openapi.editor.Document
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileDocumentManagerListener
import com.intellij.openapi.fileEditor.FileEditor
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.EditorNotificationPanel
import com.intellij.ui.EditorNotificationProvider
import com.intellij.ui.EditorNotifications
import com.intellij.util.concurrency.AppExecutorUtil
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.function.Function
import javax.swing.JComponent

@Service(Service.Level.PROJECT)
class DocSyncFileDriftState(private val project: Project) {

    private val driftByFile = ConcurrentHashMap<String, DriftReport>()
    private val dismissedFiles = ConcurrentHashMap.newKeySet<String>()
    private val pendingChecks = ConcurrentHashMap<String, Long>()

    fun getReport(file: VirtualFile): DriftReport? {
        if (dismissedFiles.contains(file.path)) return null
        return driftByFile[file.path]
    }

    fun dismiss(file: VirtualFile) {
        dismissedFiles.add(file.path)
        EditorNotifications.getInstance(project).updateNotifications(file)
    }

    fun clearFile(file: VirtualFile) {
        driftByFile.remove(file.path)
        dismissedFiles.remove(file.path)
        EditorNotifications.getInstance(project).updateNotifications(file)
    }

    private fun isSupportedApiSourceFile(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith(".java") || lower.endsWith(".go") || lower.endsWith(".py") || lower.endsWith(".ts")
    }

    private fun looksLikeApiHandler(name: String, text: String): Boolean {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".java") -> text.contains("@RestController") || text.contains("@Controller")
            lower.endsWith(".go") -> text.contains("gin.Context") ||
                text.contains(".GET(") || text.contains(".POST(") || text.contains(".PUT(") ||
                text.contains(".DELETE(") || text.contains(".PATCH(")
            lower.endsWith(".py") -> text.contains("@app.") || text.contains("@router.") ||
                text.contains("APIRouter") || text.contains("FastAPI")
            lower.endsWith(".ts") -> text.contains("@Controller(")
            else -> false
        }
    }

    fun scheduleCheck(file: VirtualFile) {
        val settings = DocSyncSettings.getInstance(project)
        if (!settings.state.autoCheckOnSave) return
        if (!isSupportedApiSourceFile(file.name)) return

        val stamp = System.currentTimeMillis()
        pendingChecks[file.path] = stamp
        dismissedFiles.remove(file.path)

        AppExecutorUtil.getAppScheduledExecutorService().schedule({
            if (project.isDisposed) return@schedule
            if (pendingChecks[file.path] != stamp) return@schedule

            val text = try {
                String(file.contentsToByteArray(), file.charset)
            } catch (_: Throwable) {
                return@schedule
            }
            // Only scan API controller/handler/router files to keep background checks ultra-fast
            if (!looksLikeApiHandler(file.name, text)) {
                driftByFile.remove(file.path)
                EditorNotifications.getInstance(project).updateNotifications(file)
                return@schedule
            }

            val modName = ApplicationManager.getApplication().runReadAction<String?> {
                ModuleUtilCore.findModuleForFile(file, project)?.name
            }
            val base = project.basePath?.replace('\\', '/')?.trimEnd('/')
            val normPath = file.path.replace('\\', '/')
            val relPath = if (!base.isNullOrBlank() && normPath.startsWith("$base/", ignoreCase = true)) {
                normPath.substring(base.length + 1)
            } else {
                normPath
            }
            val target = settings.resolveTarget(modName, relPath)
            val res = DocSyncCliRunner.runCheckJson(
                project = project,
                target = target,
                fileFilter = file.path
            )
            val parsed = DriftReportParser.parse(res.stdout)
            if (parsed != null && parsed.driftedEndpoints > 0) {
                driftByFile[file.path] = parsed
            } else {
                driftByFile.remove(file.path)
            }
            EditorNotifications.getInstance(project).updateNotifications(file)
        }, 650, TimeUnit.MILLISECONDS)
    }

    companion object {
        fun getInstance(project: Project): DocSyncFileDriftState =
            project.getService(DocSyncFileDriftState::class.java)
    }
}

class DocSyncSaveListener(private val project: Project) : FileDocumentManagerListener {
    override fun beforeDocumentSaving(document: Document) {
        if (project.isDisposed) return
        val file = FileDocumentManager.getInstance().getFile(document) ?: return
        val base = project.basePath?.replace('\\', '/')?.trimEnd('/') ?: return
        if (!file.path.replace('\\', '/').startsWith("$base/", ignoreCase = true)) return
        DocSyncFileDriftState.getInstance(project).scheduleCheck(file)
    }
}

class DocSyncDriftBannerProvider : EditorNotificationProvider {

    override fun collectNotificationData(
        project: Project,
        file: VirtualFile
    ): Function<in FileEditor, out JComponent?>? {
        if (!DocSyncSettings.getInstance(project).state.autoCheckOnSave) return null
        val report = DocSyncFileDriftState.getInstance(project).getReport(file) ?: return null
        if (report.driftedEndpoints <= 0) return null

        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured()

        return Function { editor ->
            val status = if (report.breakingCount > 0) {
                EditorNotificationPanel.Status.Warning
            } else {
                EditorNotificationPanel.Status.Info
            }
            EditorNotificationPanel(editor, status).apply {
                text = "DocSync: 检测到本文件有 ${report.driftedEndpoints} 个接口存在文档漂移" +
                    "（破坏性 ${report.breakingCount} · 警告 ${report.warningCount}）"

                if (canSync) {
                    createActionLabel("一键同步本文件接口到 $platformName") {
                        syncCurrentFile(project, file, report)
                    }
                }
                createActionLabel("查看比对面板") {
                    ToolWindowManager.getInstance(project).getToolWindow("DocSync")?.show()
                }
                createActionLabel("忽略本次") {
                    DocSyncFileDriftState.getInstance(project).dismiss(file)
                }
                createActionLabel("关闭自动提醒") {
                    DocSyncSettings.getInstance(project).state.autoCheckOnSave = false
                    DocSyncFileDriftState.getInstance(project).clearFile(file)
                }
            }
        }
    }

    private fun syncCurrentFile(project: Project, file: VirtualFile, report: DriftReport) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val keys = report.endpoints.filter { !it.isZombie }.map { it.key }
        if (keys.isEmpty()) return
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val modName = ApplicationManager.getApplication().runReadAction<String?> {
            ModuleUtilCore.findModuleForFile(file, project)?.name
        }
        val base = project.basePath?.replace('\\', '/')?.trimEnd('/')
        val normPath = file.path.replace('\\', '/')
        val relPath = if (!base.isNullOrBlank() && normPath.startsWith("$base/", ignoreCase = true)) {
            normPath.substring(base.length + 1)
        } else {
            normPath
        }
        val target = settings.resolveTarget(modName, relPath)

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在同步 ${file.name} 中的 ${keys.size} 个接口到 $platformName...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runPatchMultiple(
                    project = project,
                    endpointFilters = keys,
                    syncTarget = true,
                    dryRun = false,
                    target = target,
                    fileFilter = file.path
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        DocSyncFileDriftState.getInstance(project).clearFile(file)
                        val detail = res.stderr.ifBlank { "已安全增量同步 ${file.name} 中的 ${keys.size} 个接口到 $platformName。" }
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification("DocSync 同步成功", detail, NotificationType.INFORMATION)
                            .notify(project)
                        DocSyncToolWindowFactory.appendOutput(project, "[AUTO-SYNC OK] ${file.name} → $platformName\n$detail\n")
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 同步失败", res)
                    }
                }
            }
        })
    }
}
