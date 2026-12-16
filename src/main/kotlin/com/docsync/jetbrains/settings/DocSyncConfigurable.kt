package com.docsync.jetbrains.settings

import com.docsync.jetbrains.cli.DocSyncCliInstaller
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.FormBuilder
import java.awt.BorderLayout
import java.awt.CardLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.io.File
import java.nio.charset.StandardCharsets
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableModel

class DocSyncConfigurable(private val project: Project) : Configurable {

    private enum class DocSourceOption(val key: String, val label: String) {
        APIFOX("apifox", "Apifox 项目（推荐，支持双向对比与一键同步）"),
        SPEC("spec", "本地 OpenAPI 文件（openapi.yaml / swagger.json）"),
        SPEC_URL("spec_url", "远程 Swagger / OpenAPI URL"),
        CONFIG("config", "使用项目 .docsyncrc.yaml（不在此处覆盖）");

        override fun toString(): String = label

        companion object {
            fun fromKey(key: String): DocSourceOption =
                entries.firstOrNull { it.key == key } ?: APIFOX
        }
    }

    private val cliPathField = JBTextField()
    private val srcDirField = JBTextField()
    private val docSourceTypeBox = ComboBox(DocSourceOption.entries.toTypedArray())
    private val docSourceCardLayout = CardLayout()
    private val docSourceCards = JPanel(docSourceCardLayout)

    private val specPathField = JBTextField()
    private val specUrlField = JBTextField()
    private val apifoxProjectField = JBTextField()
    private val apifoxModuleField = JBTextField()
    private val apifoxFolderField = JBTextField()
    private val apifoxBaseUrlField = JBTextField()
    private val apifoxTokenField = JBPasswordField()
    private val uiLangBox = ComboBox(arrayOf("auto", "zh", "en"))

    private val mappingTableModel = object : DefaultTableModel(
        arrayOf("IDEA 模块名 / 目录前缀", "Apifox Module ID", "Apifox Folder ID", "源码目录覆盖（可选）"),
        0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = true
    }
    private val mappingTable = JBTable(mappingTableModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        rowHeight = 24
        putClientProperty("terminateEditOnFocusLost", true)
    }

    private val mcpPreviewArea = JBTextArea().apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        rows = 10
    }

    override fun getDisplayName(): String = "DocSync"

    override fun createComponent(): JComponent {
        val projectBase = project.basePath.orEmpty()
        srcDirField.emptyText.text = if (projectBase.isNotBlank()) {
            "默认当前项目：$projectBase"
        } else {
            "默认当前打开的项目根目录"
        }

        val testBtn = JButton("测试 CLI").apply {
            addActionListener {
                val res = DocSyncCliRunner.checkVersion(project, cliPathField.text.trim())
                if (res.exitCode == 0) {
                    Messages.showInfoMessage(project, res.stdout.ifBlank { "OK" }, "DocSync CLI")
                } else {
                    val choice = Messages.showYesNoDialog(
                        project,
                        "无法执行 docsync CLI：\n${res.stderr.ifBlank { res.stdout }}\n\n是否立即自动下载并安装最新 DocSync CLI？",
                        "DocSync CLI 未就绪",
                        "一键自动安装",
                        "取消",
                        Messages.getQuestionIcon()
                    )
                    if (choice == Messages.YES) {
                        triggerCliInstall()
                    }
                }
            }
        }
        val installBtn = JButton("一键安装 / 更新 CLI").apply {
            addActionListener { triggerCliInstall() }
        }
        val cliButtons = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 0)).apply {
            add(testBtn)
            add(installBtn)
        }
        val cliRow = JPanel(BorderLayout(8, 0)).apply {
            add(cliPathField, BorderLayout.CENTER)
            add(cliButtons, BorderLayout.EAST)
        }

        // Dynamic cards for 3-in-1 doc source
        val apifoxCard = FormBuilder.createFormBuilder()
            .addLabeledComponent("Apifox 项目 ID：", apifoxProjectField, 1, false)
            .addLabeledComponent("默认 Apifox 模块 ID（多模块可选）：", apifoxModuleField, 1, false)
            .addLabeledComponent("默认 Apifox 目标目录 ID（可选）：", apifoxFolderField, 1, false)
            .addLabeledComponent("Apifox Base URL（私有化可选）：", apifoxBaseUrlField, 1, false)
            .addLabeledComponent("Apifox Access Token（安全加密存储）：", apifoxTokenField, 1, false)
            .addTooltip("留空时自动读取系统环境变量 APIFOX_ACCESS_TOKEN；填写后通过 JetBrains PasswordSafe 加密存储")
            .panel

        specPathField.emptyText.text = "例如：./openapi.yaml 或 docs/swagger.json"
        val specCard = FormBuilder.createFormBuilder()
            .addLabeledComponent("本地 OpenAPI 文件路径：", specPathField, 1, false)
            .addTooltip("支持 OpenAPI 3.0 JSON 或 YAML 文件（相对路径基于当前 IDEA 项目根目录）")
            .panel

        specUrlField.emptyText.text = "例如：http://localhost:8080/v3/api-docs"
        val specUrlCard = FormBuilder.createFormBuilder()
            .addLabeledComponent("远程 Swagger / OpenAPI URL：", specUrlField, 1, false)
            .addTooltip("支持 SpringDoc / Swagger 在线 JSON 或 YAML 地址")
            .panel

        val configCard = FormBuilder.createFormBuilder()
            .addComponent(
                JBLabel("将直接使用当前项目根目录的 .docsyncrc.yaml 中的文档源配置，无需在此重复填写。"),
                4
            )
            .panel

        docSourceCards.add(apifoxCard, DocSourceOption.APIFOX.key)
        docSourceCards.add(specCard, DocSourceOption.SPEC.key)
        docSourceCards.add(specUrlCard, DocSourceOption.SPEC_URL.key)
        docSourceCards.add(configCard, DocSourceOption.CONFIG.key)

        docSourceTypeBox.addActionListener {
            val opt = docSourceTypeBox.selectedItem as? DocSourceOption ?: DocSourceOption.APIFOX
            docSourceCardLayout.show(docSourceCards, opt.key)
            docSourceCards.revalidate()
            docSourceCards.repaint()
        }

        // Multi-module mapping panel
        val addRowBtn = JButton("+ 添加映射").apply {
            addActionListener {
                mappingTableModel.addRow(arrayOf("", "", "", ""))
                val last = mappingTableModel.rowCount - 1
                mappingTable.setRowSelectionInterval(last, last)
                mappingTable.editCellAt(last, 0)
            }
        }
        val removeRowBtn = JButton("- 删除选中").apply {
            addActionListener {
                stopEditing()
                val row = mappingTable.selectedRow
                if (row >= 0) {
                    mappingTableModel.removeRow(row)
                }
            }
        }
        val importModulesBtn = JButton("一键导入项目模块").apply {
            addActionListener {
                stopEditing()
                val existing = collectTableMappings().map { it.moduleOrPath.lowercase() }.toMutableSet()
                val modules = ModuleManager.getInstance(project).modules
                var added = 0
                for (m in modules) {
                    val name = m.name.trim()
                    if (name.isNotEmpty() && existing.add(name.lowercase())) {
                        mappingTableModel.addRow(arrayOf(name, "", "", ""))
                        added++
                    }
                }
                if (added == 0) {
                    Messages.showInfoMessage(
                        project,
                        "未发现可新增的 IDEA 模块（共检测到 ${modules.size} 个模块，均已在列表中）。",
                        "多模块映射"
                    )
                }
            }
        }
        val mappingToolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(addRowBtn)
            add(removeRowBtn)
            add(importModulesBtn)
        }
        val mappingPanel = JPanel(BorderLayout(0, 6)).apply {
            add(mappingToolbar, BorderLayout.NORTH)
            add(JBScrollPane(mappingTable).apply {
                preferredSize = Dimension(640, 140)
            }, BorderLayout.CENTER)
        }

        // MCP quick setup panel
        val copyMcpBtn = JButton("复制 MCP JSON").apply {
            addActionListener {
                val json = buildMcpSnippet()
                mcpPreviewArea.text = json
                CopyPasteManager.getInstance().setContents(StringSelection(json))
                Messages.showInfoMessage(
                    project,
                    "已复制 DocSync MCP 配置 JSON，可直接粘贴到 Cursor / Claude Desktop / Codex 的 mcp.json 中。",
                    "MCP 配置已复制"
                )
            }
        }
        val writeCursorMcpBtn = JButton("写入项目 .cursor/mcp.json").apply {
            addActionListener { writeProjectCursorMcp() }
        }
        val refreshMcpBtn = JButton("刷新预览").apply {
            addActionListener { mcpPreviewArea.text = buildMcpSnippet() }
        }
        val mcpToolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(copyMcpBtn)
            add(writeCursorMcpBtn)
            add(refreshMcpBtn)
        }
        val mcpPanel = JPanel(BorderLayout(0, 6)).apply {
            add(mcpToolbar, BorderLayout.NORTH)
            add(JBScrollPane(mcpPreviewArea).apply {
                preferredSize = Dimension(640, 145)
            }, BorderLayout.CENTER)
        }

        val form = FormBuilder.createFormBuilder()
            .addLabeledComponent("DocSync CLI 路径：", cliRow, 1, false)
            .addTooltip("默认 docsync（自动查 PATH 及 ~/.local/bin/docsync）；已是最新版本时点击安装会自动跳过")
            .addLabeledComponent("源码目录（留空默认当前打开项目）：", srcDirField, 1, false)
            .addTooltip("留空时优先读取项目 .docsyncrc.yaml 中的 src，若无配置文件则自动使用当前 IDEA 打开的项目根目录")
            .addSeparator()
            .addLabeledComponent("目标文档源：", docSourceTypeBox, 1, false)
            .addComponent(docSourceCards, 6)
            .addLabeledComponent("输出语言 (--ui-lang)：", uiLangBox, 1, false)
            .addSeparator()
            .addComponent(JBLabel("Spring Cloud / 多模块映射（可选，未命中时回退上方默认配置）："), 6)
            .addComponent(mappingPanel, 4)
            .addTooltip("点击 Controller 图标同步时，自动匹配当前文件所属的 IDEA 模块名或子目录前缀，将接口同步到对应 Apifox 模块与目录")
            .addSeparator()
            .addComponent(JBLabel("AI / MCP 快捷接入（供 Cursor / Claude / Codex 调用 docsync mcp）："), 6)
            .addComponent(mcpPanel, 4)
            .addTooltip("IDEA 插件直接调用 CLI 无需内置 MCP；此片段使用环境变量占位符，不会明文写入 Token")
            .addComponentFillVertically(JPanel(), 0)
            .panel

        reset()
        return JBScrollPane(form).apply {
            border = null
        }
    }

    private fun triggerCliInstall() {
        DocSyncCliInstaller.installInBackground(
            project = project,
            onSuccess = { res ->
                cliPathField.text = res.executablePath
                mcpPreviewArea.text = buildMcpSnippet()
            }
        )
    }

    private fun buildMcpSnippet(): String {
        val resolved = DocSyncCliRunner.resolveExecutable(cliPathField.text.trim())
        val escapedCmd = resolved.replace("\\", "\\\\").replace("\"", "\\\"")
        return """
            {
              "mcpServers": {
                "docsync": {
                  "command": "$escapedCmd",
                  "args": ["mcp"],
                  "env": {
                    "APIFOX_ACCESS_TOKEN": "${'$'}{APIFOX_ACCESS_TOKEN}"
                  }
                }
              }
            }
        """.trimIndent()
    }

    private fun writeProjectCursorMcp() {
        val basePath = project.basePath
        if (basePath.isNullOrBlank()) {
            Messages.showErrorDialog(project, "无法获取当前项目根目录路径。", "写入失败")
            return
        }
        val cursorDir = File(basePath, ".cursor")
        val mcpFile = File(cursorDir, "mcp.json")
        if (mcpFile.exists()) {
            val overwrite = Messages.showYesNoDialog(
                project,
                "项目已存在 ${mcpFile.absolutePath}。\n是否覆盖写入？建议选「否」并点击「复制 MCP JSON」手动合并。",
                "确认覆盖 .cursor/mcp.json",
                "覆盖写入",
                "取消",
                Messages.getWarningIcon()
            )
            if (overwrite != Messages.YES) return
        }
        try {
            if (!cursorDir.exists()) cursorDir.mkdirs()
            val snippet = buildMcpSnippet()
            mcpFile.writeText(snippet + "\n", StandardCharsets.UTF_8)
            mcpPreviewArea.text = snippet
            Messages.showInfoMessage(
                project,
                "已写入：${mcpFile.absolutePath}\n请在系统环境变量中配置 APIFOX_ACCESS_TOKEN 供 AI 工具读取。",
                "写入成功"
            )
        } catch (e: Exception) {
            Messages.showErrorDialog(project, "写入失败：${e.message}", "写入失败")
        }
    }

    private fun stopEditing() {
        if (mappingTable.isEditing) {
            mappingTable.cellEditor?.stopCellEditing()
        }
    }

    private fun collectTableMappings(): List<ModuleMapping> {
        val list = mutableListOf<ModuleMapping>()
        for (i in 0 until mappingTableModel.rowCount) {
            val mod = (mappingTableModel.getValueAt(i, 0) as? String)?.trim().orEmpty()
            val apifoxMod = (mappingTableModel.getValueAt(i, 1) as? String)?.trim().orEmpty()
            val apifoxFolder = (mappingTableModel.getValueAt(i, 2) as? String)?.trim().orEmpty()
            val srcOverride = (mappingTableModel.getValueAt(i, 3) as? String)?.trim().orEmpty()
            if (mod.isNotEmpty() || apifoxMod.isNotEmpty() || apifoxFolder.isNotEmpty() || srcOverride.isNotEmpty()) {
                list.add(ModuleMapping(mod, apifoxMod, apifoxFolder, srcOverride))
            }
        }
        return list
    }

    override fun isModified(): Boolean {
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        val currentToken = String(apifoxTokenField.password).trim()
        val savedToken = svc.getApifoxToken()
        val selectedType = (docSourceTypeBox.selectedItem as? DocSourceOption)?.key ?: DocSourceOption.APIFOX.key
        return cliPathField.text.trim() != s.cliPath ||
            srcDirField.text.trim() != s.srcDir ||
            selectedType != svc.effectiveDocSourceType() ||
            specPathField.text.trim() != s.specPath ||
            specUrlField.text.trim() != s.specUrl ||
            apifoxProjectField.text.trim() != s.apifoxProjectId ||
            apifoxModuleField.text.trim() != s.apifoxModuleId ||
            apifoxFolderField.text.trim() != s.apifoxTargetFolderId ||
            apifoxBaseUrlField.text.trim() != s.apifoxBaseUrl ||
            (uiLangBox.selectedItem as? String ?: "auto") != s.uiLang ||
            currentToken != savedToken ||
            collectTableMappings() != s.moduleMappings
    }

    override fun apply() {
        stopEditing()
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        s.cliPath = cliPathField.text.trim().ifBlank { "docsync" }
        s.srcDir = srcDirField.text.trim()
        s.docSourceType = (docSourceTypeBox.selectedItem as? DocSourceOption)?.key ?: DocSourceOption.APIFOX.key
        s.specPath = specPathField.text.trim()
        s.specUrl = specUrlField.text.trim()
        s.apifoxProjectId = apifoxProjectField.text.trim()
        s.apifoxModuleId = apifoxModuleField.text.trim()
        s.apifoxTargetFolderId = apifoxFolderField.text.trim()
        s.apifoxBaseUrl = apifoxBaseUrlField.text.trim()
        s.uiLang = uiLangBox.selectedItem as? String ?: "auto"
        s.moduleMappings = collectTableMappings().toMutableList()
        svc.setApifoxToken(String(apifoxTokenField.password))
        mcpPreviewArea.text = buildMcpSnippet()
    }

    override fun reset() {
        stopEditing()
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        cliPathField.text = s.cliPath.ifBlank { "docsync" }
        srcDirField.text = s.srcDir
        val opt = DocSourceOption.fromKey(svc.effectiveDocSourceType())
        docSourceTypeBox.selectedItem = opt
        docSourceCardLayout.show(docSourceCards, opt.key)
        specPathField.text = s.specPath
        specUrlField.text = s.specUrl
        apifoxProjectField.text = s.apifoxProjectId
        apifoxModuleField.text = s.apifoxModuleId
        apifoxFolderField.text = s.apifoxTargetFolderId
        apifoxBaseUrlField.text = s.apifoxBaseUrl
        apifoxTokenField.text = svc.getApifoxToken()
        uiLangBox.selectedItem = s.uiLang.ifBlank { "auto" }

        mappingTableModel.rowCount = 0
        for (m in s.moduleMappings) {
            mappingTableModel.addRow(
                arrayOf(m.moduleOrPath, m.apifoxModuleId, m.apifoxTargetFolderId, m.srcDirOverride)
            )
        }
        mcpPreviewArea.text = buildMcpSnippet()
    }
}
