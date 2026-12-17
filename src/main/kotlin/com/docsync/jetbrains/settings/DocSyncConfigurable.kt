package com.docsync.jetbrains.settings

import com.docsync.jetbrains.cli.DocSyncCliInstaller
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowsRange
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import java.awt.BorderLayout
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

    private enum class OverwriteOption(val key: String, val label: String) {
        OVERWRITE_EXISTING("OVERWRITE_EXISTING", "覆盖已有接口（OVERWRITE_EXISTING，推荐）"),
        AUTO_MERGE("AUTO_MERGE", "智能合并（AUTO_MERGE，保留文档手写项）"),
        KEEP_EXISTING("KEEP_EXISTING", "跳过已有接口（KEEP_EXISTING，仅新增）"),
        CREATE_NEW("CREATE_NEW", "保留两者并新建（CREATE_NEW）");

        override fun toString(): String = label

        companion object {
            fun fromKey(key: String): OverwriteOption =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: OVERWRITE_EXISTING
        }
    }

    private val cliPathField = JBTextField()
    private val srcDirField = JBTextField()
    private val gitDiffBaseField = JBTextField()
    private val docSourceTypeBox = ComboBox(DocSourceOption.entries.toTypedArray())

    private val specPathField = JBTextField()
    private val specUrlField = JBTextField()
    private val apifoxProjectField = JBTextField()
    private val apifoxModuleField = JBTextField()
    private val apifoxFolderField = JBTextField()
    private val apifoxBaseUrlField = JBTextField()
    private val apifoxOverwriteBox = ComboBox(OverwriteOption.entries.toTypedArray())
    private val apifoxTokenField = JBPasswordField()
    private val uiLangBox = ComboBox(arrayOf("auto", "zh", "en"))
    private val autoCheckOnSaveBox = JBCheckBox("保存接口文件（Controller / Handler / Router）时后台静默检测漂移")
    private val checkBeforeCommitBox = JBCheckBox("Git 提交前门禁：提交后端代码前自动增量检测破坏性 (BREAKING) API 漂移")
    private val checkDescriptionsBox = JBCheckBox("检测 @Schema(description) / 注释说明变更（默认仅检测结构与类型漂移）")

    private lateinit var apifoxRows: RowsRange
    private lateinit var specRows: RowsRange
    private lateinit var specUrlRows: RowsRange
    private lateinit var configRows: RowsRange

    private val mappingTableModel = object : DefaultTableModel(
        arrayOf("IDEA 模块名 / 目录前缀", "Apifox Module ID", "Apifox 目录 (路径或ID)", "源码目录覆盖（可选）"),
        0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = true
    }
    private val mappingTable = JBTable(mappingTableModel).apply {
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        rowHeight = 24
        putClientProperty("terminateEditOnFocusLost", true)
    }

    private val mcpPreviewArea = JBTextArea().apply {
        isEditable = false
        font = Font(Font.MONOSPACED, Font.PLAIN, 12)
        rows = 9
    }

    override fun getDisplayName(): String = "DocSync"

    override fun createComponent(): JComponent {
        val projectBase = project.basePath.orEmpty()
        srcDirField.emptyText.text = if (projectBase.isNotBlank()) {
            "默认当前项目：$projectBase"
        } else {
            "默认当前打开的项目根目录"
        }
        specPathField.emptyText.text = "例如：./openapi.yaml 或 docs/swagger.json"
        specUrlField.emptyText.text = "例如：http://localhost:8080/v3/api-docs"
        apifoxProjectField.emptyText.text = "在 Apifox 项目设置中查看（纯数字 ID）"
        apifoxModuleField.emptyText.text = "留空则使用默认模块"
        apifoxFolderField.emptyText.text = "留空同步到根目录；支持填目录路径（如 社区管理/评论）或数字 Folder ID"
        apifoxBaseUrlField.emptyText.text = "默认 https://api.apifox.com（私有化部署时填写）"
        gitDiffBaseField.emptyText.text = "默认 origin/main（例如 origin/dev、origin/master）"

        val mappingPanel = createMappingPanel()
        val mcpPanel = createMcpPanel()

        val rootPanel = panel {
            group("基础环境") {
                row("DocSync CLI 路径：") {
                    cell(cliPathField)
                        .align(AlignX.FILL)
                        .resizableColumn()
                    button("测试 CLI") { testCli() }
                    button("一键安装 / 更新 CLI") { triggerCliInstall() }
                }.rowComment("默认 docsync（自动查 PATH 及 ~/.local/bin/docsync）；已是最新版本时点击安装会自动跳过")

                row("源码目录：") {
                    cell(srcDirField).align(AlignX.FILL)
                }.rowComment("留空时优先读取项目 .docsyncrc.yaml 中的 src，若无配置文件则自动使用当前 IDEA 打开的项目根目录")

                row("增量扫描基准分支：") {
                    cell(gitDiffBaseField).align(AlignX.FILL)
                }.rowComment("工具窗口点击「增量扫描 (git diff)」时对比的 Git 基准分支/标签（默认 origin/main）")

                row("输出语言：") {
                    cell(uiLangBox)
                }.rowComment("CLI 报告与提示语言（auto 自动跟随系统语言）")

                row("实时漂移提醒：") {
                    cell(autoCheckOnSaveBox)
                }.rowComment("支持 Spring Boot (.java)、Gin (.go)、FastAPI (.py)、NestJS (.ts)，走 --file 极速单文件检测，不阻塞编辑")

                row("Git 提交前门禁：") {
                    cell(checkBeforeCommitBox)
                }.rowComment("仅在配置有效文档源且本次提交包含后端业务源码时生效，未配置项目 0ms 静默放行；检测到 BREAKING 漂移时弹窗提醒")

                row("说明变更检测：") {
                    cell(checkDescriptionsBox)
                }.rowComment("开启后会透传 --check-descriptions，当代码注释或 @Schema(description) 与文档不一致时作为警告展示")
            }

            group("目标文档源") {
                row("文档源类型：") {
                    cell(docSourceTypeBox).align(AlignX.FILL)
                }

                apifoxRows = rowsRange {
                    row("Apifox 项目 ID：") {
                        cell(apifoxProjectField).align(AlignX.FILL)
                    }
                    row("默认模块 ID（可选）：") {
                        cell(apifoxModuleField).align(AlignX.FILL)
                    }
                    row("默认目录（可选）：") {
                        cell(apifoxFolderField).align(AlignX.FILL)
                    }.rowComment("支持直接填写中文目录路径（如 社区管理/评论，不存在时 Apifox 自动创建）或数字 Folder ID")
                    row("Base URL（可选）：") {
                        cell(apifoxBaseUrlField).align(AlignX.FILL)
                    }
                    row("已有接口冲突策略：") {
                        cell(apifoxOverwriteBox).align(AlignX.FILL)
                    }.rowComment("控制同步到 Apifox 时如何处理已存在的同名接口与数据模型")
                    row("Access Token：") {
                        cell(apifoxTokenField).align(AlignX.FILL)
                    }.rowComment("留空时自动读取环境变量 APIFOX_ACCESS_TOKEN；填写后通过 JetBrains PasswordSafe 加密存储")
                }

                specRows = rowsRange {
                    row("OpenAPI 文件路径：") {
                        cell(specPathField).align(AlignX.FILL)
                    }.rowComment("支持 OpenAPI 3.0 JSON 或 YAML 文件（相对路径基于当前 IDEA 项目根目录）")
                }

                specUrlRows = rowsRange {
                    row("Swagger / OpenAPI URL：") {
                        cell(specUrlField).align(AlignX.FILL)
                    }.rowComment("支持 SpringDoc / Swagger 在线 JSON 或 YAML 地址")
                }

                configRows = rowsRange {
                    row {
                        comment("将直接使用当前项目根目录的 <code>.docsyncrc.yaml</code> 中的文档源配置，无需在此重复填写。")
                    }
                }
            }

            val hasMappings = DocSyncSettings.getInstance(project).state.moduleMappings.isNotEmpty()
            collapsibleGroup("Spring Cloud / 多模块映射（可选）") {
                row {
                    comment("点击 Controller 图标同步时，自动匹配所属 IDEA 模块名或子目录前缀，将接口同步到对应的 Apifox 模块与目录；未命中时回退上方默认配置。")
                }
                row {
                    cell(mappingPanel).align(AlignX.FILL)
                }
            }.apply {
                expanded = hasMappings
            }

            collapsibleGroup("AI / MCP 快捷接入（供 Cursor / Claude / Codex 使用）") {
                row {
                    comment("IDEA 插件直接调用 CLI，无需内置运行 MCP；下方提供标准配置片段供 AI 编程工具调用 <code>docsync mcp</code>（不写入明文 Token）。")
                }
                row {
                    cell(mcpPanel).align(AlignX.FILL)
                }
            }.apply {
                expanded = false
            }
        }

        docSourceTypeBox.addActionListener { updateDocSourceVisibility() }

        reset()
        return JBScrollPane(rootPanel).apply {
            border = null
        }
    }

    private fun updateDocSourceVisibility() {
        val opt = docSourceTypeBox.selectedItem as? DocSourceOption ?: DocSourceOption.APIFOX
        apifoxRows.visible(opt == DocSourceOption.APIFOX)
        specRows.visible(opt == DocSourceOption.SPEC)
        specUrlRows.visible(opt == DocSourceOption.SPEC_URL)
        configRows.visible(opt == DocSourceOption.CONFIG)
    }

    private fun createMappingPanel(): JPanel {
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
                val rows = mappingTable.selectedRows
                if (rows.isNotEmpty()) {
                    rows.sortedDescending().forEach { mappingTableModel.removeRow(it) }
                }
            }
        }
        val clearRowsBtn = JButton("清空").apply {
            addActionListener {
                stopEditing()
                if (mappingTableModel.rowCount == 0) return@addActionListener
                val confirm = Messages.showYesNoDialog(
                    project,
                    "确认清空全部 ${mappingTableModel.rowCount} 条多模块映射配置？",
                    "确认清空",
                    "确认清空",
                    "取消",
                    Messages.getWarningIcon()
                )
                if (confirm == Messages.YES) {
                    mappingTableModel.rowCount = 0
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
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(addRowBtn)
            add(removeRowBtn)
            add(clearRowsBtn)
            add(importModulesBtn)
        }
        return JPanel(BorderLayout(0, 6)).apply {
            add(toolbar, BorderLayout.NORTH)
            add(JBScrollPane(mappingTable).apply {
                preferredSize = Dimension(640, 150)
            }, BorderLayout.CENTER)
        }
    }

    private fun createMcpPanel(): JPanel {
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
        val toolbar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 0)).apply {
            add(copyMcpBtn)
            add(writeCursorMcpBtn)
            add(refreshMcpBtn)
        }
        return JPanel(BorderLayout(0, 6)).apply {
            add(toolbar, BorderLayout.NORTH)
            add(JBScrollPane(mcpPreviewArea).apply {
                preferredSize = Dimension(640, 145)
            }, BorderLayout.CENTER)
        }
    }

    private fun testCli() {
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
        val selectedOverwrite = (apifoxOverwriteBox.selectedItem as? OverwriteOption)?.key ?: OverwriteOption.OVERWRITE_EXISTING.key
        return cliPathField.text.trim() != s.cliPath ||
            srcDirField.text.trim() != s.srcDir ||
            gitDiffBaseField.text.trim().ifBlank { "origin/main" } != s.gitDiffBase.ifBlank { "origin/main" } ||
            selectedType != svc.effectiveDocSourceType() ||
            specPathField.text.trim() != s.specPath ||
            specUrlField.text.trim() != s.specUrl ||
            apifoxProjectField.text.trim() != s.apifoxProjectId ||
            apifoxModuleField.text.trim() != s.apifoxModuleId ||
            apifoxFolderField.text.trim() != s.apifoxTargetFolderId ||
            apifoxBaseUrlField.text.trim() != s.apifoxBaseUrl ||
            selectedOverwrite != s.apifoxOverwriteBehavior.ifBlank { "OVERWRITE_EXISTING" } ||
            (uiLangBox.selectedItem as? String ?: "auto") != s.uiLang ||
            autoCheckOnSaveBox.isSelected != s.autoCheckOnSave ||
            checkBeforeCommitBox.isSelected != s.checkBeforeCommit ||
            checkDescriptionsBox.isSelected != s.checkDescriptions ||
            currentToken != savedToken ||
            collectTableMappings() != s.moduleMappings
    }

    override fun apply() {
        stopEditing()
        val svc = DocSyncSettings.getInstance(project)
        val s = svc.state
        s.cliPath = cliPathField.text.trim().ifBlank { "docsync" }
        s.srcDir = srcDirField.text.trim()
        s.gitDiffBase = gitDiffBaseField.text.trim().ifBlank { "origin/main" }
        s.docSourceType = (docSourceTypeBox.selectedItem as? DocSourceOption)?.key ?: DocSourceOption.APIFOX.key
        s.specPath = specPathField.text.trim()
        s.specUrl = specUrlField.text.trim()
        s.apifoxProjectId = apifoxProjectField.text.trim()
        s.apifoxModuleId = apifoxModuleField.text.trim()
        s.apifoxTargetFolderId = apifoxFolderField.text.trim()
        s.apifoxBaseUrl = apifoxBaseUrlField.text.trim()
        s.apifoxOverwriteBehavior = (apifoxOverwriteBox.selectedItem as? OverwriteOption)?.key ?: OverwriteOption.OVERWRITE_EXISTING.key
        s.uiLang = uiLangBox.selectedItem as? String ?: "auto"
        s.autoCheckOnSave = autoCheckOnSaveBox.isSelected
        s.checkBeforeCommit = checkBeforeCommitBox.isSelected
        s.checkDescriptions = checkDescriptionsBox.isSelected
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
        gitDiffBaseField.text = s.gitDiffBase.ifBlank { "origin/main" }
        val opt = DocSourceOption.fromKey(svc.effectiveDocSourceType())
        docSourceTypeBox.selectedItem = opt
        updateDocSourceVisibility()
        specPathField.text = s.specPath
        specUrlField.text = s.specUrl
        apifoxProjectField.text = s.apifoxProjectId
        apifoxModuleField.text = s.apifoxModuleId
        apifoxFolderField.text = s.apifoxTargetFolderId
        apifoxBaseUrlField.text = s.apifoxBaseUrl
        apifoxOverwriteBox.selectedItem = OverwriteOption.fromKey(s.apifoxOverwriteBehavior)
        apifoxTokenField.text = svc.getApifoxToken()
        uiLangBox.selectedItem = s.uiLang.ifBlank { "auto" }
        autoCheckOnSaveBox.isSelected = s.autoCheckOnSave
        checkBeforeCommitBox.isSelected = s.checkBeforeCommit
        checkDescriptionsBox.isSelected = s.checkDescriptions

        mappingTableModel.rowCount = 0
        for (m in s.moduleMappings) {
            mappingTableModel.addRow(
                arrayOf(m.moduleOrPath, m.apifoxModuleId, m.apifoxTargetFolderId, m.srcDirOverride)
            )
        }
        mcpPreviewArea.text = buildMcpSnippet()
    }
}
