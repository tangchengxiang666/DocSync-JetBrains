package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.CliResult
import com.docsync.jetbrains.cli.DocSyncCliInstaller
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.EndpointDrift
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.io.File

/**
 * Optional language-specific navigator (e.g. Java/Spring PSI in IntelliJ IDEA).
 * Registered via optional plugin dependency so GoLand / PyCharm / WebStorm never load Java PSI classes.
 */
interface DocSyncLanguageNavigator {
    fun navigateToEndpoint(project: Project, drift: EndpointDrift): Boolean
    fun navigateToField(project: Project, drift: EndpointDrift, fieldPath: String): Boolean

    companion object {
        val EP_NAME: ExtensionPointName<DocSyncLanguageNavigator> =
            ExtensionPointName.create("com.docsync.jetbrains.languageNavigator")
    }
}

object DocSyncPlatformSupport {

    /**
     * Flushes all modified editor documents to disk so DocSync CLI always reads the latest code.
     */
    fun saveAllDocumentsNow() {
        val app = ApplicationManager.getApplication()
        if (app.isDispatchThread) {
            FileDocumentManager.getInstance().saveAllDocuments()
        } else {
            app.invokeAndWait {
                FileDocumentManager.getInstance().saveAllDocuments()
            }
        }
    }

    fun notifyCliError(project: Project, title: String, res: CliResult) {
        val isOutdated = DocSyncCliRunner.isOutdatedCliFlagError(res)
        val rawErr = res.stderr.ifBlank { res.stdout }.ifBlank { "未知错误，请检查 Settings → Tools → DocSync 配置" }
        val err = if (isOutdated) {
            "当前本地 DocSync CLI 版本过低，不支持已开启的新参数（$rawErr）。请点击下方按钮一键升级到最新版本。"
        } else {
            rawErr
        }
        val notif = NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification(title, err, NotificationType.ERROR)
        if (DocSyncCliRunner.isNotFoundError(res)) {
            notif.addAction(NotificationAction.createSimple("立即一键安装 DocSync CLI") {
                notif.expire()
                DocSyncCliInstaller.installInBackground(project)
            })
        } else if (isOutdated) {
            notif.addAction(NotificationAction.createSimple("立即一键升级 DocSync CLI") {
                notif.expire()
                DocSyncCliInstaller.installInBackground(project)
            })
        }
        notif.notify(project)
    }

    fun notifyInfo(project: Project, title: String, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification(title, content, NotificationType.INFORMATION)
            .notify(project)
    }
}

/**
 * Cross-IDE source navigator: delegates to language-specific PSI navigators (e.g. Java/Spring in IDEA)
 * when available, and falls back to file + line navigation for GoLand, PyCharm, WebStorm, etc.
 */
object DocSyncSourceNavigator {

    fun navigateToEndpoint(project: Project, drift: EndpointDrift) {
        for (nav in DocSyncLanguageNavigator.EP_NAME.extensionList) {
            if (nav.navigateToEndpoint(project, drift)) return
        }
        val vf = resolveVirtualFile(project, drift.sourceFile)
        if (vf != null) {
            val line = (drift.line - 1).coerceAtLeast(0)
            OpenFileDescriptor(project, vf, line, 0).navigate(true)
            return
        }
        DocSyncPlatformSupport.notifyInfo(
            project,
            "未找到接口声明",
            "代码中未定位到 ${drift.key}（可能是文档残留的僵尸接口）。"
        )
    }

    fun navigateToField(project: Project, drift: EndpointDrift, fieldPath: String) {
        for (nav in DocSyncLanguageNavigator.EP_NAME.extensionList) {
            if (nav.navigateToField(project, drift, fieldPath)) return
        }
        val vf = resolveVirtualFile(project, drift.sourceFile)
        if (vf != null) {
            val line = (drift.line - 1).coerceAtLeast(0)
            OpenFileDescriptor(project, vf, line, 0).navigate(true)
            return
        }
        DocSyncPlatformSupport.notifyInfo(
            project,
            "未找到接口声明",
            "代码中未定位到 ${drift.key}（可能是文档残留的僵尸接口）。"
        )
    }

    private fun resolveVirtualFile(project: Project, sourceFile: String): VirtualFile? {
        if (sourceFile.isBlank()) return null
        val f = File(sourceFile)
        val abs = if (f.isAbsolute) f else project.basePath?.let { File(it, sourceFile) } ?: f
        return LocalFileSystem.getInstance().findFileByIoFile(abs)
    }
}
