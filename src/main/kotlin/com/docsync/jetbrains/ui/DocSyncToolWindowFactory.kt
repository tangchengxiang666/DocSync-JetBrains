package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DocSyncCliInstaller
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.spring.SpringEndpointLineMarkerProvider
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.ContentFactory
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.Font
import java.util.concurrent.ConcurrentHashMap
import javax.swing.JButton
import javax.swing.JPanel

class DocSyncToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val outputArea = JBTextArea().apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 13)
            text = "点击上方按钮扫描全项目漂移，或在 Spring Boot Controller 接口行号左侧点击 DocSync 图标进行单接口同步。\n"
        }
        outputAreas[project] = outputArea

        val checkAllBtn = JButton("🔍 全量检测 (docsync check)").apply {
            addActionListener { runCheckTask(project, null) }
        }
        val checkDiffBtn = JButton("🔀 增量检测 (git diff origin/main)").apply {
            addActionListener { runCheckTask(project, "origin/main") }
        }
        val installCliBtn = JButton("⬇ 安装/更新 CLI").apply {
            addActionListener {
                DocSyncCliInstaller.installInBackground(
                    project = project,
                    onSuccess = { res ->
                        appendOutput(project, "[CLI INSTALLED] DocSync ${res.version} -> ${res.executablePath}\n")
                    }
                )
            }
        }
        val settingsBtn = JButton("⚙ 设置").apply {
            addActionListener {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "DocSync")
            }
        }
        val clearBtn = JButton("清空").apply {
            addActionListener { outputArea.text = "" }
        }

        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(checkAllBtn)
            add(checkDiffBtn)
            add(installCliBtn)
            add(settingsBtn)
            add(clearBtn)
        }

        val panel = JPanel(BorderLayout()).apply {
            add(toolbar, BorderLayout.NORTH)
            add(JBScrollPane(outputArea), BorderLayout.CENTER)
        }

        val content = ContentFactory.getInstance().createContent(panel, "", false)
        toolWindow.contentManager.addContent(content)
    }

    private fun runCheckTask(project: Project, gitDiffBase: String?) {
        val title = if (gitDiffBase == null) "DocSync: 正在全量检测 API 漂移..." else "DocSync: 正在增量检测 ($gitDiffBase)..."
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runCheck(project, gitDiffBase)
                ApplicationManager.getApplication().invokeLater {
                    if (DocSyncCliRunner.isNotFoundError(res)) {
                        SpringEndpointLineMarkerProvider.notifyCliError(project, "DocSync CLI 未安装", res)
                    }
                    val out = buildString {
                        if (res.stdout.isNotBlank()) appendLine(res.stdout)
                        if (res.stderr.isNotBlank()) appendLine(res.stderr)
                        if (res.stdout.isBlank() && res.stderr.isBlank()) appendLine("完成（退出码：${res.exitCode}）")
                    }
                    showOutput(project, out)
                }
            }
        })
    }

    companion object {
        private val outputAreas = ConcurrentHashMap<Project, JBTextArea>()

        fun showOutput(project: Project, text: String) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            tw?.show {
                outputAreas[project]?.text = text
            }
        }

        fun appendOutput(project: Project, text: String) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            tw?.show {
                outputAreas[project]?.append("\n$text")
            }
        }
    }
}
