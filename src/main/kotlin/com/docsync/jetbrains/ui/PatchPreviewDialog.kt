package com.docsync.jetbrains.ui

import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.docsync.jetbrains.spring.SpringEndpoint
import com.docsync.jetbrains.spring.SpringEndpointLineMarkerProvider
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.JComponent
import javax.swing.JPanel

class PatchPreviewDialog(
    private val project: Project,
    private val titleLabel: String,
    private val patchJson: String,
    private val onConfirmSync: (() -> Unit)? = null
) : DialogWrapper(project) {

    private val settings = DocSyncSettings.getInstance(project)
    private val platformName = settings.activePlatformDisplayName()
    private val canSync = onConfirmSync != null && settings.isSyncTargetConfigured()
    private val syncDisabledReason = settings.syncDisabledReason()

    constructor(
        project: Project,
        endpoint: SpringEndpoint,
        patchJson: String,
        target: ResolvedTarget? = null
    ) : this(
        project = project,
        titleLabel = endpoint.key + (target?.matchedRule?.let { " [$it]" }.orEmpty()),
        patchJson = patchJson,
        onConfirmSync = {
            SpringEndpointLineMarkerProvider.syncSingleEndpoint(project, endpoint.key, target)
        }
    )

    init {
        title = "DocSync OpenAPI 3.0.3 补丁预览 — $titleLabel"
        setOKButtonText("同步到 $platformName")
        setCancelButtonText("关闭")
        init()
        if (!canSync) {
            isOKActionEnabled = false
            okAction.putValue(
                Action.SHORT_DESCRIPTION,
                syncDisabledReason ?: "当前文档源为只读或未配置同步目标，仅支持预览与复制 JSON"
            )
        } else {
            okAction.putValue(Action.SHORT_DESCRIPTION, "增量同步此补丁到 $platformName")
        }
    }

    override fun createCenterPanel(): JComponent {
        val textArea = JBTextArea(patchJson.ifBlank { "{}" }).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 13)
        }
        return JPanel(BorderLayout()).apply {
            preferredSize = Dimension(780, 540)
            add(JBScrollPane(textArea), BorderLayout.CENTER)
        }
    }

    override fun createActions(): Array<Action> {
        return if (onConfirmSync == null) {
            arrayOf(cancelAction)
        } else {
            super.createActions()
        }
    }

    override fun createLeftSideActions(): Array<Action> {
        val copyAction = object : AbstractAction("复制 JSON") {
            override fun actionPerformed(e: ActionEvent?) {
                CopyPasteManager.getInstance().setContents(StringSelection(patchJson))
            }
        }
        return arrayOf(copyAction)
    }

    override fun doOKAction() {
        super.doOKAction()
        onConfirmSync?.invoke()
    }
}
