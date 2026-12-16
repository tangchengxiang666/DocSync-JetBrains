package com.docsync.jetbrains.settings

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBTextField
import com.intellij.util.ui.FormBuilder
import java.awt.BorderLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel

class DocSyncConfigurable(private val project: Project) : Configurable {
    private val cliPathField = JBTextField()
    private val srcDirField = JBTextField()
    private val specPathField = JBTextField()
    private val specUrlField = JBTextField()
    private val apifoxProjectField = JBTextField()
    private val apifoxModuleField = JBTextField()
    private val apifoxFolderField = JBTextField()
    private val apifoxBaseUrlField = JBTextField()
    private val apifoxTokenField = JBPasswordField()
    private val uiLangBox = ComboBox(arrayOf("auto", "zh", "en"))

    override fun getDisplayName(): String = "DocSync"

    override fun createComponent(): JComponent {
        val testBtn = JButton("测试 CLI / Test CLI").apply {
            addActionListener {
                val res = DocSyncCliRunner.checkVersion(project, cliPathField.text.trim())
                if (res.exitCode == 0) {
                    Messages.showInfoMessage(project, res.stdout.ifBlank { "OK" }, "DocSync CLI")
                } else {
                    Messages.showErrorDialog(
                        project,
                        "无法执行 docsync CLI：\n${res.stderr.ifBlank { res.stdout }}\n\n请先安装 DocSync（https://docsync.tangchengxiang.win:8443）或填写完整路径。",
                        "DocSync CLI"
                    )
                }
            }
        }
        val cliRow = JPanel(BorderLayout(8, 0)).apply {
            add(cliPathField, BorderLayout.CENTER)
            add(testBtn, BorderLayout.EAST)
        }

        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent("DocSync CLI 路径：", cliRow, 1, false)
            .addTooltip("默认 docsync（自动查 PATH 及 ~/.local/bin/docsync）；若未加入 PATH 请填写绝对路径")
            .addLabeledComponent("源码目录（可选，覆盖 .docsyncrc.yaml）：", srcDirField, 1, false)
            .addLabeledComponent("本地 OpenAPI 文件（三选一）：", specPathField, 1, false)
            .addLabeledComponent("远程 Swagger/OpenAPI URL（三选一）：", specUrlField, 1, false)
            .addSeparator()
            .addLabeledComponent("Apifox 项目 ID（三选一）：", apifoxProjectField, 1, false)
            .addLabeledComponent("Apifox 模块 ID（多模块可选）：", apifoxModuleField, 1, false)
            .addLabeledComponent("Apifox 目标目录 ID（可选）：", apifoxFolderField, 1, false)
            .addLabeledComponent("Apifox Base URL（私有化可选）：", apifoxBaseUrlField, 1, false)
            .addLabeledComponent("Apifox Access Token（安全加密存储）：", apifoxTokenField, 1, false)
            .addTooltip("留空时自动读取系统环境变量 APIFOX_ACCESS_TOKEN；填写后通过 JetBrains PasswordSafe 加密存储")
            .addSeparator()
            .addLabeledComponent("输出语言 (--ui-lang)：", uiLangBox, 1, false)
            .addComponentFillVertically(JPanel(), 0)
            .panel

        reset()
        return form
    }

    override fun isModified(): Boolean {
        val s = DocSyncSettings.getInstance(project).state
        val currentToken = String(apifoxTokenField.password).trim()
        val savedToken = DocSyncSettings.getInstance(project).getApifoxToken()
        return cliPathField.text.trim() != s.cliPath ||
            srcDirField.text.trim() != s.srcDir ||
            specPathField.text.trim() != s.specPath ||
            specUrlField.text.trim() != s.specUrl ||
            apifoxProjectField.text.trim() != s.apifoxProjectId ||
            apifoxModuleField.text.trim() != s.apifoxModuleId ||
            apifoxFolderField.text.trim() != s.apifoxTargetFolderId ||
            apifoxBaseUrlField.text.trim() != s.apifoxBaseUrl ||
            (uiLangBox.selectedItem as? String ?: "auto") != s.uiLang ||
            currentToken != savedToken
    }

    override fun apply() {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        s.cliPath = cliPathField.text.trim().ifBlank { "docsync" }
        s.srcDir = srcDirField.text.trim()
        s.specPath = specPathField.text.trim()
        s.specUrl = specUrlField.text.trim()
        s.apifoxProjectId = apifoxProjectField.text.trim()
        s.apifoxModuleId = apifoxModuleField.text.trim()
        s.apifoxTargetFolderId = apifoxFolderField.text.trim()
        s.apifoxBaseUrl = apifoxBaseUrlField.text.trim()
        s.uiLang = uiLangBox.selectedItem as? String ?: "auto"
        svc.setApifoxToken(String(apifoxTokenField.password))
    }

    override fun reset() {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        cliPathField.text = s.cliPath.ifBlank { "docsync" }
        srcDirField.text = s.srcDir
        specPathField.text = s.specPath
        specUrlField.text = s.specUrl
        apifoxProjectField.text = s.apifoxProjectId
        apifoxModuleField.text = s.apifoxModuleId
        apifoxFolderField.text = s.apifoxTargetFolderId
        apifoxBaseUrlField.text = s.apifoxBaseUrl
        apifoxTokenField.text = svc.getApifoxToken()
        uiLangBox.selectedItem = s.uiLang.ifBlank { "auto" }
    }
}
