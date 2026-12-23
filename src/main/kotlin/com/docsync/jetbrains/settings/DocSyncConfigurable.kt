package com.docsync.jetbrains.settings

import com.docsync.jetbrains.cli.DocSyncCliInstaller
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.DriftReportParser
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.options.Configurable
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.TextBrowseFolderListener
import com.intellij.openapi.ui.TextFieldWithBrowseButton
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPasswordField
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.dsl.builder.AlignX
import com.intellij.ui.dsl.builder.RowsRange
import com.intellij.ui.dsl.builder.panel
import com.intellij.ui.table.JBTable
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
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
        APIFOX("apifox", "Apifox（支持双向对比与一键增量同步）"),
        POSTMAN("postman", "Postman（本地 Collection v2.1 .json 或远程 UID）"),
        YAPI("yapi", "YApi（开放接口直连与智能合并同步）"),
        APIPOST("apipost", "ApiPost（OpenAPI 网关直连同步）"),
        SPEC("spec", "本地 OpenAPI 文件（openapi.yaml / swagger.json）"),
        SPEC_URL("spec_url", "远程 Swagger / OpenAPI URL（只读对比）"),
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

    private enum class ApiPostOverwriteOption(val key: String, val label: String) {
        OVERWRITE_EXISTING("OVERWRITE_EXISTING", "覆盖已有接口（OVERWRITE_EXISTING，推荐）"),
        AUTO_MERGE("AUTO_MERGE", "智能合并（AUTO_MERGE）"),
        KEEP_EXISTING("KEEP_EXISTING", "跳过已有接口（KEEP_EXISTING，仅新增）");

        override fun toString(): String = label

        companion object {
            fun fromKey(key: String): ApiPostOverwriteOption =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: OVERWRITE_EXISTING
        }
    }

    private enum class YApiMergeOption(val key: String, val label: String) {
        GOOD("good", "智能合并（good，推荐，保留手写备注）"),
        NORMAL("normal", "普通模式（normal，不覆盖已有接口）"),
        MERGE("merge", "完全覆盖（merge，以代码为准覆盖文档）");

        override fun toString(): String = label

        companion object {
            fun fromKey(key: String): YApiMergeOption =
                entries.firstOrNull { it.key.equals(key, ignoreCase = true) } ?: GOOD
        }
    }

    private val cliPathField = JBTextField()
    private val srcDirField = JBTextField()
    private val gitDiffBaseField = JBTextField()
    private val docSourceTypeBox = ComboBox(DocSourceOption.entries.toTypedArray())

    private val testConnectionBtn = JButton("测试连接", AllIcons.Actions.Execute)
    private val connectionStatusLabel = JBLabel("").apply {
        isVisible = false
    }

    // Apifox
    private val apifoxProjectField = JBTextField()
    private val apifoxModuleField = JBTextField()
    private val apifoxFolderField = JBTextField()
    private val apifoxBaseUrlField = JBTextField()
    private val apifoxOverwriteBox = ComboBox(OverwriteOption.entries.toTypedArray())
    private val apifoxTokenField = JBPasswordField()

    // Postman
    private val postmanCollectionField = TextFieldWithBrowseButton()
    private val postmanTargetFolderField = JBTextField()
    private val postmanBaseUrlField = JBTextField()
    private val postmanApiKeyField = JBPasswordField()

    // YApi
    private val yapiUrlField = JBTextField()
    private val yapiProjectField = JBTextField()
    private val yapiCatField = JBTextField()
    private val yapiMergeBox = ComboBox(YApiMergeOption.entries.toTypedArray())
    private val yapiTokenField = JBPasswordField()

    // ApiPost
    private val apipostProjectField = JBTextField()
    private val apipostTargetFolderField = JBTextField()
    private val apipostUrlField = JBTextField()
    private val apipostOverwriteBox = ComboBox(ApiPostOverwriteOption.entries.toTypedArray())
    private val apipostTokenField = JBPasswordField()

    // Spec / URL
    private val specPathField = JBTextField()
    private val specUrlField = JBTextField()

    // General
    private val uiLangBox = ComboBox(arrayOf("auto", "zh", "en"))
    private val autoCheckOnSaveBox = JBCheckBox("保存接口文件（Controller / Handler / Router）时后台静默检测漂移")
    private val checkBeforeCommitBox = JBCheckBox("Git 提交前门禁：提交后端代码前自动增量检测破坏性 (BREAKING) API 漂移")
    private val checkDescriptionsBox = JBCheckBox("检测 @Schema(description) / 注释说明变更（默认仅检测结构与类型漂移）")

    private lateinit var apifoxRows: RowsRange
    private lateinit var postmanRows: RowsRange
    private lateinit var yapiRows: RowsRange
    private lateinit var apipostRows: RowsRange
    private lateinit var specRows: RowsRange
    private lateinit var specUrlRows: RowsRange
    private lateinit var configRows: RowsRange

    @Volatile
    private var loadedSavedTokens: PlatformTokens = PlatformTokens()

    private val mappingTableModel = object : DefaultTableModel(
        arrayOf("IDEA 模块名 / 目录前缀", "模块 / 子项目 ID (可选)", "目标目录 / YApi 分类 (可选)", "源码目录覆盖 (可选)"),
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

        val postmanTextField = postmanCollectionField.textField as? JBTextField
        postmanTextField?.emptyText?.text = "本地 .postman_collection.json 路径，或 Postman Cloud Collection UID"
        val jsonDescriptor = FileChooserDescriptorFactory.createSingleFileDescriptor("json")
            .withTitle("选择 Postman Collection v2.1 文件")
            .withDescription("选择本地导出的 Postman Collection (.json) 文件")
        postmanCollectionField.addBrowseFolderListener(object : TextBrowseFolderListener(jsonDescriptor, project) {
            override fun chosenFileToResultingText(chosenFile: com.intellij.openapi.vfs.VirtualFile): String {
                val chosen = chosenFile.path.replace('\\', '/')
                val base = this@DocSyncConfigurable.project.basePath?.replace('\\', '/')?.trimEnd('/')
                return if (!base.isNullOrBlank() && chosen.startsWith("$base/", ignoreCase = true)) {
                    chosen.substring(base.length + 1)
                } else {
                    chosenFile.path
                }
            }
        })
        postmanTargetFolderField.emptyText.text = "留空同步到根目录；支持嵌套目录路径（如 Order/V2）"
        postmanBaseUrlField.emptyText.text = "默认 https://api.getpostman.com"

        yapiUrlField.emptyText.text = "例如：https://yapi.company.com"
        yapiProjectField.emptyText.text = "可选，留空时通过项目 Token 自动识别"
        yapiCatField.emptyText.text = "可选，填写分类名称或数字 catid"

        apipostProjectField.emptyText.text = "填写 ApiPost 项目 ID"
        apipostTargetFolderField.emptyText.text = "留空同步到默认目录；支持填写目录名称"
        apipostUrlField.emptyText.text = "默认 https://open.apipost.net（私有化/V7 网关时填写）"

        gitDiffBaseField.emptyText.text = "默认 origin/main（例如 origin/dev、origin/master）"

        testConnectionBtn.addActionListener { testDocSourceConnection() }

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
                    cell(docSourceTypeBox)
                        .align(AlignX.FILL)
                        .resizableColumn()
                    cell(testConnectionBtn)
                }
                row("") {
                    cell(connectionStatusLabel).align(AlignX.FILL)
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

                postmanRows = rowsRange {
                    row("Collection 路径或 UID：") {
                        cell(postmanCollectionField).align(AlignX.FILL)
                    }.rowComment("本地 .json 文件无需 API Key，支持原位无损合并；远程 Collection UID 需配置下方 API Key")
                    row("默认目录路径（可选）：") {
                        cell(postmanTargetFolderField).align(AlignX.FILL)
                    }.rowComment("同步新增接口时自动归入的嵌套 Folder 路径（以 / 分隔）")
                    row("Base URL（可选）：") {
                        cell(postmanBaseUrlField).align(AlignX.FILL)
                    }
                    row("Postman API Key：") {
                        cell(postmanApiKeyField).align(AlignX.FILL)
                    }.rowComment("仅远程 Collection UID 模式必填；留空自动读取 POSTMAN_API_KEY，填写后通过 PasswordSafe 加密存储")
                }

                yapiRows = rowsRange {
                    row("YApi 服务地址：") {
                        cell(yapiUrlField).align(AlignX.FILL)
                    }
                    row("项目 ID（可选）：") {
                        cell(yapiProjectField).align(AlignX.FILL)
                    }.rowComment("留空时自动调用 /api/project/get 识别项目 ID 与 basepath")
                    row("默认分类（可选）：") {
                        cell(yapiCatField).align(AlignX.FILL)
                    }.rowComment("填写分类名称或数字 catid，增量同步时自动归入对应分类")
                    row("导入合并策略：") {
                        cell(yapiMergeBox).align(AlignX.FILL)
                    }.rowComment("控制 YApi /api/open/import_data 的 merge 参数（推荐 good 智能合并）")
                    row("项目 Token：") {
                        cell(yapiTokenField).align(AlignX.FILL)
                    }.rowComment("留空时自动读取环境变量 YAPI_TOKEN；填写后通过 JetBrains PasswordSafe 加密存储")
                }

                apipostRows = rowsRange {
                    row("ApiPost 项目 ID：") {
                        cell(apipostProjectField).align(AlignX.FILL)
                    }
                    row("默认目录（可选）：") {
                        cell(apipostTargetFolderField).align(AlignX.FILL)
                    }
                    row("服务地址（可选）：") {
                        cell(apipostUrlField).align(AlignX.FILL)
                    }.rowComment("默认 https://open.apipost.net（支持私有化/V7 开放网关）")
                    row("已有接口冲突策略：") {
                        cell(apipostOverwriteBox).align(AlignX.FILL)
                    }
                    row("OpenAPI Token：") {
                        cell(apipostTokenField).align(AlignX.FILL)
                    }.rowComment("留空时自动读取环境变量 APIPOST_TOKEN；填写后通过 JetBrains PasswordSafe 加密存储")
                }

                specRows = rowsRange {
                    row("OpenAPI 文件路径：") {
                        cell(specPathField).align(AlignX.FILL)
                    }.rowComment("支持 OpenAPI 3.0 JSON 或 YAML 文件（相对路径基于项目根目录），同步时通过 --apply 原位合并")
                }

                specUrlRows = rowsRange {
                    row("Swagger / OpenAPI URL：") {
                        cell(specUrlField).align(AlignX.FILL)
                    }.rowComment("支持 SpringDoc / Swagger 在线 JSON 或 YAML 地址（只读文档源，支持对比与预览补丁）")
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
                    comment("自动匹配所属 IDEA 模块名或子目录前缀：Apifox 映射 Module ID / 目录，Postman 与 ApiPost 映射目标目录，YApi 映射子项目 ID / 分类；未命中时回退上方默认配置。")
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

        docSourceTypeBox.addActionListener {
            updateDocSourceVisibility()
            clearConnectionStatus()
            mcpPreviewArea.text = buildMcpSnippet()
        }

        reset()
        return JBScrollPane(rootPanel).apply {
            border = null
        }
    }

    private fun updateDocSourceVisibility() {
        val opt = docSourceTypeBox.selectedItem as? DocSourceOption ?: DocSourceOption.APIFOX
        apifoxRows.visible(opt == DocSourceOption.APIFOX)
        postmanRows.visible(opt == DocSourceOption.POSTMAN)
        yapiRows.visible(opt == DocSourceOption.YAPI)
        apipostRows.visible(opt == DocSourceOption.APIPOST)
        specRows.visible(opt == DocSourceOption.SPEC)
        specUrlRows.visible(opt == DocSourceOption.SPEC_URL)
        configRows.visible(opt == DocSourceOption.CONFIG)
    }

    private fun clearConnectionStatus() {
        connectionStatusLabel.isVisible = false
        connectionStatusLabel.icon = null
        connectionStatusLabel.text = ""
        connectionStatusLabel.toolTipText = null
    }

    private fun setConnectionStatusLoading(message: String) {
        testConnectionBtn.isEnabled = false
        testConnectionBtn.text = "正在测试..."
        connectionStatusLabel.isVisible = true
        connectionStatusLabel.icon = AllIcons.Process.Step_1
        connectionStatusLabel.foreground = UIUtil.getContextHelpForeground()
        connectionStatusLabel.text = message
        connectionStatusLabel.toolTipText = null
    }

    private fun setConnectionStatusSuccess(message: String) {
        testConnectionBtn.isEnabled = true
        testConnectionBtn.text = "测试连接"
        connectionStatusLabel.isVisible = true
        connectionStatusLabel.icon = AllIcons.General.InspectionsOK
        connectionStatusLabel.foreground = JBColor(Color(0x2E7D32), Color(0x6AAB73))
        connectionStatusLabel.text = message
        connectionStatusLabel.toolTipText = message
    }

    private fun setConnectionStatusError(shortMessage: String, fullDetail: String) {
        testConnectionBtn.isEnabled = true
        testConnectionBtn.text = "测试连接"
        connectionStatusLabel.isVisible = true
        connectionStatusLabel.icon = AllIcons.General.Error
        connectionStatusLabel.foreground = JBColor(Color(0xC62828), Color(0xFF6B68))
        connectionStatusLabel.text = shortMessage
        connectionStatusLabel.toolTipText = fullDetail
    }

    private fun buildLiveStateSnapshot(): DocSyncSettings.State {
        val selectedType = (docSourceTypeBox.selectedItem as? DocSourceOption)?.key ?: DocSourceOption.APIFOX.key
        return DocSyncSettings.State(
            cliPath = cliPathField.text.trim().ifBlank { "docsync" },
            srcDir = srcDirField.text.trim(),
            docSourceType = selectedType,
            specPath = specPathField.text.trim(),
            specUrl = specUrlField.text.trim(),
            apifoxProjectId = apifoxProjectField.text.trim(),
            apifoxModuleId = apifoxModuleField.text.trim(),
            apifoxTargetFolderId = apifoxFolderField.text.trim(),
            apifoxBaseUrl = apifoxBaseUrlField.text.trim(),
            apifoxOverwriteBehavior = (apifoxOverwriteBox.selectedItem as? OverwriteOption)?.key
                ?: OverwriteOption.OVERWRITE_EXISTING.key,
            postmanCollection = postmanCollectionField.text.trim(),
            postmanBaseUrl = postmanBaseUrlField.text.trim(),
            postmanTargetFolder = postmanTargetFolderField.text.trim(),
            yapiUrl = yapiUrlField.text.trim(),
            yapiProjectId = yapiProjectField.text.trim(),
            yapiCat = yapiCatField.text.trim(),
            yapiMerge = (yapiMergeBox.selectedItem as? YApiMergeOption)?.key ?: YApiMergeOption.GOOD.key,
            apipostProjectId = apipostProjectField.text.trim(),
            apipostUrl = apipostUrlField.text.trim(),
            apipostTargetFolder = apipostTargetFolderField.text.trim(),
            apipostOverwriteBehavior = (apipostOverwriteBox.selectedItem as? ApiPostOverwriteOption)?.key
                ?: ApiPostOverwriteOption.OVERWRITE_EXISTING.key,
            gitDiffBase = gitDiffBaseField.text.trim().ifBlank { "origin/main" },
            uiLang = uiLangBox.selectedItem as? String ?: "auto",
            autoCheckOnSave = autoCheckOnSaveBox.isSelected,
            checkBeforeCommit = checkBeforeCommitBox.isSelected,
            checkDescriptions = checkDescriptionsBox.isSelected
        )
    }

    private fun buildLiveTokensSnapshot(): PlatformTokens {
        return PlatformTokens(
            apifoxToken = String(apifoxTokenField.password).trim()
                .ifBlank { System.getenv("APIFOX_ACCESS_TOKEN")?.trim().orEmpty() },
            postmanApiKey = String(postmanApiKeyField.password).trim()
                .ifBlank { System.getenv("POSTMAN_API_KEY")?.trim().orEmpty() },
            yapiToken = String(yapiTokenField.password).trim()
                .ifBlank { System.getenv("YAPI_TOKEN")?.trim().orEmpty() },
            apipostToken = String(apipostTokenField.password).trim()
                .ifBlank { System.getenv("APIPOST_TOKEN")?.trim().orEmpty() }
        )
    }

    private fun invokeOnSettingsEdt(action: () -> Unit) {
        val modality = if (docSourceTypeBox.isDisplayable) {
            ModalityState.stateForComponent(docSourceTypeBox)
        } else {
            ModalityState.any()
        }
        ApplicationManager.getApplication().invokeLater({
            if (!project.isDisposed) action()
        }, modality)
    }

    private fun updateTokenFieldPlaceholders() {
        fun placeholderFor(envVar: String): String {
            return if (!System.getenv(envVar).isNullOrBlank()) {
                "当前自动使用环境变量 $envVar（留空即可，输入可覆盖）"
            } else {
                "留空时自动读取环境变量 $envVar"
            }
        }
        apifoxTokenField.emptyText.text = placeholderFor("APIFOX_ACCESS_TOKEN")
        postmanApiKeyField.emptyText.text = placeholderFor("POSTMAN_API_KEY")
        yapiTokenField.emptyText.text = placeholderFor("YAPI_TOKEN")
        apipostTokenField.emptyText.text = placeholderFor("APIPOST_TOKEN")
    }

    private fun testDocSourceConnection() {
        val liveState = buildLiveStateSnapshot()
        val liveTokens = buildLiveTokensSnapshot()
        val basePath = project.basePath
        val platformName = DocSyncSettings.activePlatformDisplayName(liveState, basePath)

        setConnectionStatusLoading("正在测试 $platformName 连接...")

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在测试 $platformName 文档源连接...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val sourceType = DocSyncSettings.effectiveCliSourceType(liveState, basePath)

                // Fast local file validation for local spec or local Postman Collection .json
                if (sourceType == "spec") {
                    val err = validateLocalFile(liveState.specPath, basePath, expectJson = false)
                    invokeOnSettingsEdt {
                        if (err == null) {
                            setConnectionStatusSuccess("本地 OpenAPI 文件可读且格式有效：${liveState.specPath}")
                        } else {
                            setConnectionStatusError(err, err)
                        }
                    }
                    return
                }
                if (sourceType == "postman" && DocSyncSettings.isLocalPostmanCollectionPath(liveState.postmanCollection, basePath)) {
                    val err = validateLocalFile(liveState.postmanCollection, basePath, expectJson = true)
                    invokeOnSettingsEdt {
                        if (err == null) {
                            setConnectionStatusSuccess("本地 Postman Collection 文件可读且 JSON 有效：${liveState.postmanCollection}")
                        } else {
                            setConnectionStatusError(err, err)
                        }
                    }
                    return
                }

                // Basic pre-check before spawning CLI
                if (!DocSyncSettings.isDocSourceConfigured(
                        state = liveState,
                        apifoxToken = liveTokens.apifoxToken,
                        projectBasePath = basePath,
                        postmanApiKey = liveTokens.postmanApiKey,
                        yapiToken = liveTokens.yapiToken,
                        apipostToken = liveTokens.apipostToken
                    )
                ) {
                    val reason = DocSyncSettings.syncDisabledReason(
                        state = liveState,
                        apifoxToken = liveTokens.apifoxToken,
                        projectBasePath = basePath,
                        postmanApiKey = liveTokens.postmanApiKey,
                        yapiToken = liveTokens.yapiToken,
                        apipostToken = liveTokens.apipostToken
                    ) ?: "请先填写完整的 $platformName 配置后再测试连接"
                    invokeOnSettingsEdt {
                        setConnectionStatusError(reason, reason)
                    }
                    return
                }

                val res = DocSyncCliRunner.testDocSourceConnection(project, liveState, liveTokens, indicator)
                invokeOnSettingsEdt {
                    if (res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                        clearConnectionStatus()
                        testConnectionBtn.isEnabled = true
                        testConnectionBtn.text = "测试连接"
                        return@invokeOnSettingsEdt
                    }
                    if (res.exitCode == 0) {
                        val parsed = DriftReportParser.parse(res.stdout)
                        val detail = if (parsed != null) {
                            "连接 $platformName 成功（已检测 ${parsed.checkedEndpoints} 个接口，漂移 ${parsed.driftedEndpoints} 个）"
                        } else {
                            "连接 $platformName 成功"
                        }
                        setConnectionStatusSuccess(detail)
                        return@invokeOnSettingsEdt
                    }

                    val rawErr = res.stderr.ifBlank { res.stdout }.ifBlank { "连接失败（退出码 ${res.exitCode}）" }
                    if (DocSyncCliRunner.isNotFoundError(res)) {
                        setConnectionStatusError("未找到 DocSync CLI，请先安装 CLI", rawErr)
                        val choice = Messages.showYesNoDialog(
                            project,
                            "无法执行 docsync CLI：\n$rawErr\n\n是否立即自动下载并安装最新 DocSync CLI？",
                            "DocSync CLI 未就绪",
                            "一键自动安装",
                            "取消",
                            Messages.getQuestionIcon()
                        )
                        if (choice == Messages.YES) triggerCliInstall()
                    } else if (DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                        setConnectionStatusError("本地 DocSync CLI 版本过旧，不支持当前平台参数，请先升级", rawErr)
                        val choice = Messages.showYesNoDialog(
                            project,
                            "当前本地 DocSync CLI 版本过旧，不支持 $platformName 新参数：\n$rawErr\n\n是否立即一键升级到最新版本？",
                            "需要升级 DocSync CLI",
                            "一键升级 CLI",
                            "取消",
                            Messages.getWarningIcon()
                        )
                        if (choice == Messages.YES) triggerCliInstall()
                    } else {
                        val oneLine = rawErr.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
                            .let { if (it.length > 110) it.take(110) + "..." else it }
                        setConnectionStatusError("连接失败：$oneLine", rawErr)
                        Messages.showErrorDialog(project, rawErr, "测试 $platformName 连接失败")
                    }
                }
            }
        })
    }

    private fun validateLocalFile(rawPath: String, basePath: String?, expectJson: Boolean): String? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return "请先填写本地文件路径"
        val file = File(trimmed).let { f ->
            if (f.isAbsolute || basePath.isNullOrBlank()) f else File(basePath, trimmed)
        }
        if (!file.exists()) return "文件不存在：${file.path}"
        if (!file.isFile) return "目标路径不是有效文件：${file.path}"
        if (!file.canRead()) return "文件不可读，请检查权限：${file.path}"
        val content = try {
            file.readText(StandardCharsets.UTF_8).trim()
        } catch (e: Exception) {
            return "读取文件失败：${e.message}"
        }
        if (content.isEmpty()) return "文件内容为空：${file.name}"
        if (expectJson || file.name.lowercase().endsWith(".json")) {
            if (!content.startsWith("{") && !content.startsWith("[")) {
                return "文件不是合法的 JSON 格式：${file.name}"
            }
        }
        return null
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
        val cliPath = cliPathField.text.trim()
        ProgressManager.getInstance().run(object : Task.Backgroundable(project, "DocSync: 正在检测 CLI 版本...", true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.checkVersion(project, cliPath)
                invokeOnSettingsEdt {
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
        })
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

    private fun currentMcpEnvVarName(): String? {
        val opt = docSourceTypeBox.selectedItem as? DocSourceOption ?: DocSourceOption.APIFOX
        return when (opt) {
            DocSourceOption.APIFOX -> "APIFOX_ACCESS_TOKEN"
            DocSourceOption.POSTMAN -> "POSTMAN_API_KEY"
            DocSourceOption.YAPI -> "YAPI_TOKEN"
            DocSourceOption.APIPOST -> "APIPOST_TOKEN"
            DocSourceOption.SPEC, DocSourceOption.SPEC_URL -> null
            DocSourceOption.CONFIG -> {
                val active = DocSyncSettings.activePlatformKey(buildLiveStateSnapshot(), project.basePath)
                when (active) {
                    "apifox" -> "APIFOX_ACCESS_TOKEN"
                    "postman" -> "POSTMAN_API_KEY"
                    "yapi" -> "YAPI_TOKEN"
                    "apipost" -> "APIPOST_TOKEN"
                    else -> null
                }
            }
        }
    }

    private fun buildMcpSnippet(): String {
        val resolved = DocSyncCliRunner.resolveExecutable(cliPathField.text.trim())
        val escapedCmd = resolved.replace("\\", "\\\\").replace("\"", "\\\"")
        val envKey = currentMcpEnvVarName()
        val envBlock = if (envKey != null) {
            """
                  "env": {
                    "$envKey": "${'$'}{$envKey}"
                  }"""
        } else {
            """
                  "env": {}"""
        }
        return """
            {
              "mcpServers": {
                "docsync": {
                  "command": "$escapedCmd",
                  "args": ["mcp"],
            $envBlock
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
            val envHint = currentMcpEnvVarName()?.let { "\n请在系统环境变量中配置 $it 供 AI 工具读取。" }.orEmpty()
            Messages.showInfoMessage(
                project,
                "已写入：${mcpFile.absolutePath}$envHint",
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
        val saved = loadedSavedTokens
        val selectedType = (docSourceTypeBox.selectedItem as? DocSourceOption)?.key ?: DocSourceOption.APIFOX.key
        val selectedOverwrite = (apifoxOverwriteBox.selectedItem as? OverwriteOption)?.key
            ?: OverwriteOption.OVERWRITE_EXISTING.key
        val selectedYapiMerge = (yapiMergeBox.selectedItem as? YApiMergeOption)?.key
            ?: YApiMergeOption.GOOD.key
        val selectedApipostOverwrite = (apipostOverwriteBox.selectedItem as? ApiPostOverwriteOption)?.key
            ?: ApiPostOverwriteOption.OVERWRITE_EXISTING.key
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
            postmanCollectionField.text.trim() != s.postmanCollection ||
            postmanTargetFolderField.text.trim() != s.postmanTargetFolder ||
            postmanBaseUrlField.text.trim() != s.postmanBaseUrl ||
            yapiUrlField.text.trim() != s.yapiUrl ||
            yapiProjectField.text.trim() != s.yapiProjectId ||
            yapiCatField.text.trim() != s.yapiCat ||
            selectedYapiMerge != s.yapiMerge.ifBlank { "good" } ||
            apipostProjectField.text.trim() != s.apipostProjectId ||
            apipostTargetFolderField.text.trim() != s.apipostTargetFolder ||
            apipostUrlField.text.trim() != s.apipostUrl ||
            selectedApipostOverwrite != s.apipostOverwriteBehavior.ifBlank { "OVERWRITE_EXISTING" } ||
            (uiLangBox.selectedItem as? String ?: "auto") != s.uiLang ||
            autoCheckOnSaveBox.isSelected != s.autoCheckOnSave ||
            checkBeforeCommitBox.isSelected != s.checkBeforeCommit ||
            checkDescriptionsBox.isSelected != s.checkDescriptions ||
            String(apifoxTokenField.password).trim() != saved.apifoxToken ||
            String(postmanApiKeyField.password).trim() != saved.postmanApiKey ||
            String(yapiTokenField.password).trim() != saved.yapiToken ||
            String(apipostTokenField.password).trim() != saved.apipostToken ||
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
        s.apifoxOverwriteBehavior = (apifoxOverwriteBox.selectedItem as? OverwriteOption)?.key
            ?: OverwriteOption.OVERWRITE_EXISTING.key
        s.postmanCollection = postmanCollectionField.text.trim()
        s.postmanTargetFolder = postmanTargetFolderField.text.trim()
        s.postmanBaseUrl = postmanBaseUrlField.text.trim()
        s.yapiUrl = yapiUrlField.text.trim()
        s.yapiProjectId = yapiProjectField.text.trim()
        s.yapiCat = yapiCatField.text.trim()
        s.yapiMerge = (yapiMergeBox.selectedItem as? YApiMergeOption)?.key ?: YApiMergeOption.GOOD.key
        s.apipostProjectId = apipostProjectField.text.trim()
        s.apipostTargetFolder = apipostTargetFolderField.text.trim()
        s.apipostUrl = apipostUrlField.text.trim()
        s.apipostOverwriteBehavior = (apipostOverwriteBox.selectedItem as? ApiPostOverwriteOption)?.key
            ?: ApiPostOverwriteOption.OVERWRITE_EXISTING.key
        s.uiLang = uiLangBox.selectedItem as? String ?: "auto"
        s.autoCheckOnSave = autoCheckOnSaveBox.isSelected
        s.checkBeforeCommit = checkBeforeCommitBox.isSelected
        s.checkDescriptions = checkDescriptionsBox.isSelected
        s.moduleMappings = collectTableMappings().toMutableList()

        val newApifoxToken = String(apifoxTokenField.password).trim()
        val newPostmanKey = String(postmanApiKeyField.password).trim()
        val newYapiToken = String(yapiTokenField.password).trim()
        val newApipostToken = String(apipostTokenField.password).trim()
        loadedSavedTokens = PlatformTokens(
            apifoxToken = newApifoxToken,
            postmanApiKey = newPostmanKey,
            yapiToken = newYapiToken,
            apipostToken = newApipostToken
        )

        // Write PasswordSafe credentials off EDT
        AppExecutorUtil.getAppExecutorService().execute {
            if (project.isDisposed) return@execute
            svc.setApifoxToken(newApifoxToken)
            svc.setPostmanApiKey(newPostmanKey)
            svc.setYapiToken(newYapiToken)
            svc.setApipostToken(newApipostToken)
        }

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
        clearConnectionStatus()

        specPathField.text = s.specPath
        specUrlField.text = s.specUrl
        apifoxProjectField.text = s.apifoxProjectId
        apifoxModuleField.text = s.apifoxModuleId
        apifoxFolderField.text = s.apifoxTargetFolderId
        apifoxBaseUrlField.text = s.apifoxBaseUrl
        apifoxOverwriteBox.selectedItem = OverwriteOption.fromKey(s.apifoxOverwriteBehavior)

        postmanCollectionField.text = s.postmanCollection
        postmanTargetFolderField.text = s.postmanTargetFolder
        postmanBaseUrlField.text = s.postmanBaseUrl

        yapiUrlField.text = s.yapiUrl
        yapiProjectField.text = s.yapiProjectId
        yapiCatField.text = s.yapiCat
        yapiMergeBox.selectedItem = YApiMergeOption.fromKey(s.yapiMerge)

        apipostProjectField.text = s.apipostProjectId
        apipostTargetFolderField.text = s.apipostTargetFolder
        apipostUrlField.text = s.apipostUrl
        apipostOverwriteBox.selectedItem = ApiPostOverwriteOption.fromKey(s.apipostOverwriteBehavior)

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

        // Load PasswordSafe-stored tokens off EDT; keep fields empty when only env vars are present
        // so Apply never accidentally persists environment variables into PasswordSafe.
        updateTokenFieldPlaceholders()
        loadedSavedTokens = PlatformTokens()
        apifoxTokenField.text = ""
        postmanApiKeyField.text = ""
        yapiTokenField.text = ""
        apipostTokenField.text = ""

        svc.preloadStoredTokensAsync { stored ->
            invokeOnSettingsEdt {
                val prev = loadedSavedTokens
                loadedSavedTokens = stored
                if (String(apifoxTokenField.password).trim() == prev.apifoxToken) {
                    apifoxTokenField.text = stored.apifoxToken
                }
                if (String(postmanApiKeyField.password).trim() == prev.postmanApiKey) {
                    postmanApiKeyField.text = stored.postmanApiKey
                }
                if (String(yapiTokenField.password).trim() == prev.yapiToken) {
                    yapiTokenField.text = stored.yapiToken
                }
                if (String(apipostTokenField.password).trim() == prev.apipostToken) {
                    apipostTokenField.text = stored.apipostToken
                }
            }
        }
    }
}
