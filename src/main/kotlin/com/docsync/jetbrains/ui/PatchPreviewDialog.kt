package com.docsync.jetbrains.ui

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
    private val onConfirmSync: () -> Unit
) : DialogWrapper(project) {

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
            SpringEndpointLineMarkerProvider.syncSingleEndpointToApifox(project, endpoint, target)
        }
    )

    init {
        title = "DocSync OpenAPI 3.0.3 补丁预览 — $titleLabel"
        setOKButtonText("同步到 Apifox")
        setCancelButtonText("关闭")
        init()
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
        onConfirmSync()
    }
}
