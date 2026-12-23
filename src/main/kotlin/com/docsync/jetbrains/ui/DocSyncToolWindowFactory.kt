package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.DriftReport
import com.docsync.jetbrains.cli.DriftReportParser
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.http.DocSyncHttpScratchOpener
import com.docsync.jetbrains.settings.DocSyncIgnoreWriter
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.intellij.icons.AllIcons
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.JBColor
import com.intellij.ui.JBSplitter
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.table.JBTable
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.FlowLayout
import java.awt.Font
import java.awt.datatransfer.StringSelection
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.ConcurrentHashMap
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.SwingUtilities
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.table.AbstractTableModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel

class DocSyncToolWindowFactory : ToolWindowFactory {

    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val logArea = JBTextArea().apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, 13)
            text = "点击「全量扫描」或「增量扫描」查看可视化接口比对清单，或在 Controller 方法行号旁点击 DocSync 图标进行单接口同步。\n"
        }
        outputAreas[project] = logArea

        val boardPanel = DriftBoardPanel(project)
        boardPanels[project] = boardPanel
        val logPanel = createLogPanel(logArea)

        Disposer.register(toolWindow.disposable) {
            outputAreas.remove(project)
            boardPanels.remove(project)
        }

        val cf = ContentFactory.getInstance()
        val boardContent = cf.createContent(boardPanel, "接口比对", false)
        val logContent = cf.createContent(logPanel, "日志输出", false)
        toolWindow.contentManager.addContent(boardContent)
        toolWindow.contentManager.addContent(logContent)
    }

    private fun createLogPanel(outputArea: JBTextArea): JPanel {
        val clearBtn = JButton("清空日志").apply {
            addActionListener { outputArea.text = "" }
        }
        val topBar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(clearBtn)
        }
        return JPanel(BorderLayout()).apply {
            add(topBar, BorderLayout.NORTH)
            add(JBScrollPane(outputArea), BorderLayout.CENTER)
        }
    }

    data class ReportRowData(
        val drift: EndpointDrift,
        val moduleName: String = "",
        val target: ResolvedTarget? = null
    )

    companion object {
        private val outputAreas = ConcurrentHashMap<Project, JBTextArea>()
        private val boardPanels = ConcurrentHashMap<Project, DriftBoardPanel>()

        fun showReport(
            project: Project,
            report: DriftReport,
            rows: List<ReportRowData>,
            scopeTag: String = ""
        ) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            tw?.show {
                val boardContent = tw.contentManager.findContent("接口比对")
                if (boardContent != null) {
                    tw.contentManager.setSelectedContent(boardContent)
                }
                boardPanels[project]?.loadExternalReport(report, rows, scopeTag)
            }
        }

        fun showOutput(project: Project, text: String) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            tw?.show {
                outputAreas[project]?.text = text
                val logContent = tw.contentManager.findContent("日志输出")
                if (logContent != null) {
                    tw.contentManager.setSelectedContent(logContent)
                }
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

private class DriftBoardPanel(private val project: Project) : JPanel(BorderLayout()) {

    private var currentReport: DriftReport? = null
    private val allRows = mutableListOf<EndpointRow>()
    private val visibleRows = mutableListOf<EndpointRow>()

    private val summaryLabel = JBLabel("尚未扫描 — 点击「全量扫描」或「增量扫描」加载接口比对清单")
    private val severityFilterBox = ComboBox(arrayOf("全部", "破坏性 (BREAKING)", "警告 (WARNING)", "僵尸接口 (ZOMBIE)"))
    private val moduleFilterBox = ComboBox(arrayOf("全部模块"))
    private val moduleScopeBox = ComboBox<String>()
    private val moduleRootMap = LinkedHashMap<String, String>()
    private var suppressModuleFilterEvent = false
    private val searchField = JBTextField(16).apply {
        emptyText.text = "搜索接口路径或方法..."
    }

    private val syncSelectedBtn = JButton("同步已勾选 (0)", AllIcons.Actions.Upload)
    private val previewSelectedBtn = JButton("预览已勾选补丁", AllIcons.Actions.Preview)
    private val toggleSelectAllBtn = JButton("全选", AllIcons.Actions.Selectall)

    private val endpointTableModel = EndpointTableModel()
    private val endpointTable = JBTable(endpointTableModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        rowHeight = 26
        columnModel.getColumn(0).apply {
            preferredWidth = 36
            maxWidth = 42
        }
        columnModel.getColumn(1).apply {
            preferredWidth = 92
            maxWidth = 110
            cellRenderer = SeverityCellRenderer()
        }
        columnModel.getColumn(2).apply {
            preferredWidth = 72
            maxWidth = 88
            cellRenderer = MethodCellRenderer()
        }
        columnModel.getColumn(3).preferredWidth = 340
        columnModel.getColumn(4).apply {
            preferredWidth = 72
            maxWidth = 90
        }
    }

    private val detailTitleLabel = JBLabel("选择左侧任意接口查看漂移明细").apply {
        font = font.deriveFont(Font.BOLD, 13f)
        toolTipText = "点击复制接口路径"
    }
    private val detailJumpBtn = JButton("跳转源码", AllIcons.Actions.EditSource).apply { isEnabled = false }
    private val detailCopyPathBtn = JButton("复制路径", AllIcons.Actions.Copy).apply { isEnabled = false }
    private val detailSyncOneBtn = JButton("同步此接口", AllIcons.Actions.Upload).apply { isEnabled = false }
    private val detailPreviewOneBtn = JButton("预览补丁", AllIcons.Actions.Preview).apply { isEnabled = false }
    private val detailDiffBtn = JButton("左右对比差异", AllIcons.Actions.Diff).apply { isEnabled = false }
    private val detailTableModel = object : DefaultTableModel(
        arrayOf("级别", "变更类型", "字段 / 位置", "变更说明"),
        0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val detailTable = JBTable(detailTableModel).apply {
        rowHeight = 24
        columnModel.getColumn(0).apply {
            preferredWidth = 88
            maxWidth = 105
            cellRenderer = SeverityCellRenderer()
        }
        columnModel.getColumn(1).apply {
            preferredWidth = 120
            maxWidth = 150
        }
        columnModel.getColumn(2).preferredWidth = 200
        columnModel.getColumn(3).preferredWidth = 320
    }

    init {
        refreshModuleScopeOptions()
        DocSyncSettings.getInstance(project).preloadTokensAsync {
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    updateSelectionButtons()
                    renderSelectedDetail()
                }
            }
        }

        val scanAllBtn = JButton("全量扫描", AllIcons.Actions.Find).apply {
            addActionListener { runScan(gitDiffBase = null) }
        }
        val scanDiffBtn = JButton("增量扫描 (git diff)", AllIcons.Vcs.Branch).apply {
            toolTipText = "对比设置中的增量扫描基准分支（默认 origin/main）"
            addActionListener {
                val baseRef = DocSyncSettings.getInstance(project).state.gitDiffBase.trim().ifBlank { "origin/main" }
                runScan(gitDiffBase = baseRef)
            }
        }
        toggleSelectAllBtn.addActionListener {
            val selectable = visibleRows.filter { !it.drift.isZombie }
            val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
            if (allSelected) {
                selectable.forEach { it.selected = false }
            } else {
                selectable.forEach { it.selected = true }
            }
            endpointTableModel.fireTableDataChanged()
            updateSelectionButtons()
        }
        val settingsBtn = JButton("设置", AllIcons.General.Settings).apply {
            addActionListener {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, "DocSync")
                refreshModuleScopeOptions()
                DocSyncSettings.getInstance(project).preloadTokensAsync {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            updateSelectionButtons()
                            renderSelectedDetail()
                        }
                    }
                }
            }
        }

        syncSelectedBtn.isEnabled = false
        syncSelectedBtn.addActionListener { syncSelectedEndpoints() }
        previewSelectedBtn.isEnabled = false
        previewSelectedBtn.addActionListener { previewSelectedEndpoints() }

        detailJumpBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            DocSyncSourceNavigator.navigateToEndpoint(project, row.drift)
        }
        detailCopyPathBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            copyPathToClipboard(row.drift.path)
        }
        detailTitleLabel.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val row = selectedVisibleRow() ?: return
                copyPathToClipboard(row.drift.path)
            }
        })
        detailSyncOneBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            syncEndpointsWithConfirm(listOf(row.drift.key), explicitTarget = row.target)
        }
        detailPreviewOneBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            previewEndpoints(listOf(row.drift.key), row.drift.key, explicitTarget = row.target)
        }
        detailDiffBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            EndpointDiffViewer.show(project, row.drift, row.target ?: resolveSelectedScopeTarget())
        }

        endpointTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val rowIdx = endpointTable.rowAtPoint(e.point)
                val colIdx = endpointTable.columnAtPoint(e.point)
                if (rowIdx < 0 || rowIdx >= visibleRows.size) return
                val ep = visibleRows[rowIdx].drift
                if (SwingUtilities.isLeftMouseButton(e) && e.clickCount == 2 && colIdx != 0) {
                    DocSyncSourceNavigator.navigateToEndpoint(project, ep)
                }
            }

            override fun mousePressed(e: MouseEvent) = maybeShowContextMenu(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowContextMenu(e)

            private fun maybeShowContextMenu(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val rowIdx = endpointTable.rowAtPoint(e.point)
                if (rowIdx < 0 || rowIdx >= visibleRows.size) return
                endpointTable.setRowSelectionInterval(rowIdx, rowIdx)
                val epRow = visibleRows[rowIdx]
                val ep = epRow.drift
                val menu = JPopupMenu().apply {
                    if (!ep.isZombie) {
                        add(JMenuItem("跳转到接口声明", AllIcons.Actions.EditSource).apply {
                            addActionListener { DocSyncSourceNavigator.navigateToEndpoint(project, ep) }
                        })
                        add(JMenuItem("生成 HTTP Client (.http) 调试请求", AllIcons.Actions.Execute).apply {
                            addActionListener {
                                DocSyncHttpScratchOpener.openForEndpoint(
                                    project = project,
                                    method = ep.method,
                                    path = ep.path,
                                    target = epRow.target ?: resolveSelectedScopeTarget(),
                                    fileFilter = ep.sourceFile.ifBlank { null }
                                )
                            }
                        })
                        addSeparator()
                    }
                    add(JMenuItem("复制接口路径 (${ep.path})", AllIcons.Actions.Copy).apply {
                        addActionListener { copyPathToClipboard(ep.path) }
                    })
                    add(JMenuItem("复制完整接口 (${ep.key})", AllIcons.Actions.Copy).apply {
                        addActionListener { copyPathToClipboard(ep.key) }
                    })
                    if (!ep.isZombie) {
                        addSeparator()
                        add(JMenuItem("预览 OpenAPI 补丁", AllIcons.Actions.Preview).apply {
                            addActionListener { previewEndpoints(listOf(ep.key), ep.key, explicitTarget = epRow.target) }
                        })
                        val settings = DocSyncSettings.getInstance(project)
                        val platformName = settings.activePlatformDisplayName()
                        val canSync = settings.isSyncTargetConfigured()
                        val disabledReason = settings.syncDisabledReason()
                        add(JMenuItem("同步此接口到 $platformName", AllIcons.Actions.Upload).apply {
                            isEnabled = canSync
                            toolTipText = if (canSync) "同步此接口到 $platformName" else disabledReason
                            addActionListener { syncEndpointsWithConfirm(listOf(ep.key), explicitTarget = epRow.target) }
                        })
                    }
                    addSeparator()
                    add(JMenuItem("忽略此接口（写入 .docsyncrc.yaml）", AllIcons.Actions.Cancel).apply {
                        addActionListener { ignoreEndpoint(ep.key) }
                    })
                }
                menu.show(e.component, e.x, e.y)
            }
        })

        detailTable.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                if (!SwingUtilities.isLeftMouseButton(e) || e.clickCount != 2) return
                val detailIdx = detailTable.rowAtPoint(e.point)
                if (detailIdx < 0 || detailIdx >= detailTableModel.rowCount) return
                val epRow = selectedVisibleRow() ?: return
                val fieldPath = detailTableModel.getValueAt(detailIdx, 2)?.toString().orEmpty()
                DocSyncSourceNavigator.navigateToField(project, epRow.drift, fieldPath)
            }

            override fun mousePressed(e: MouseEvent) = maybeShowDetailMenu(e)
            override fun mouseReleased(e: MouseEvent) = maybeShowDetailMenu(e)

            private fun maybeShowDetailMenu(e: MouseEvent) {
                if (!e.isPopupTrigger) return
                val detailIdx = detailTable.rowAtPoint(e.point)
                if (detailIdx < 0 || detailIdx >= detailTableModel.rowCount) return
                detailTable.setRowSelectionInterval(detailIdx, detailIdx)
                val epRow = selectedVisibleRow() ?: return
                val fieldPath = detailTableModel.getValueAt(detailIdx, 2)?.toString().orEmpty()
                val leafField = fieldPath.substringAfterLast('.').removeSuffix("[]").trim()
                val menu = JPopupMenu().apply {
                    add(JMenuItem("跳转到字段定义 ($fieldPath)", AllIcons.Actions.EditSource).apply {
                        addActionListener { DocSyncSourceNavigator.navigateToField(project, epRow.drift, fieldPath) }
                    })
                    add(JMenuItem("复制字段路径", AllIcons.Actions.Copy).apply {
                        addActionListener { copyPathToClipboard(fieldPath) }
                    })
                    if (fieldPath.isNotBlank() && fieldPath != "-" && fieldPath != "endpoint") {
                        addSeparator()
                        add(JMenuItem("忽略此字段路径 ($fieldPath)", AllIcons.Actions.Cancel).apply {
                            addActionListener { ignoreFieldPattern(fieldPath) }
                        })
                        if (leafField.isNotEmpty() && leafField != fieldPath) {
                            add(JMenuItem("全局忽略所有同名字段 (*.$leafField)", AllIcons.Actions.Cancel).apply {
                                addActionListener { ignoreFieldPattern("*.$leafField") }
                            })
                        }
                    }
                }
                menu.show(e.component, e.x, e.y)
            }
        })

        severityFilterBox.addActionListener { applyFilters() }
        moduleFilterBox.addActionListener {
            if (!suppressModuleFilterEvent) applyFilters()
        }
        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = applyFilters()
            override fun removeUpdate(e: DocumentEvent?) = applyFilters()
            override fun changedUpdate(e: DocumentEvent?) = applyFilters()
        })

        endpointTable.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                renderSelectedDetail()
            }
        }

        val actionBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 4)).apply {
            add(scanAllBtn)
            add(scanDiffBtn)
            add(JBLabel("模块范围:"))
            add(moduleScopeBox)
            add(syncSelectedBtn)
            add(previewSelectedBtn)
            add(settingsBtn)
        }

        val filterBar = JPanel(FlowLayout(FlowLayout.LEFT, 6, 2)).apply {
            add(JBLabel("级别:"))
            add(severityFilterBox)
            add(JBLabel("模块:"))
            add(moduleFilterBox)
            add(JBLabel("过滤:"))
            add(searchField)
            add(toggleSelectAllBtn)
            add(summaryLabel)
        }

        val headerPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(actionBar)
            add(filterBar)
        }

        val detailHeader = JPanel(BorderLayout(8, 0)).apply {
            add(detailTitleLabel, BorderLayout.CENTER)
            val rightBtns = JPanel(FlowLayout(FlowLayout.RIGHT, 6, 2)).apply {
                add(detailJumpBtn)
                add(detailCopyPathBtn)
                add(detailDiffBtn)
                add(detailPreviewOneBtn)
                add(detailSyncOneBtn)
            }
            add(rightBtns, BorderLayout.EAST)
        }
        val detailPanel = JPanel(BorderLayout(0, 6)).apply {
            add(detailHeader, BorderLayout.NORTH)
            add(JBScrollPane(detailTable), BorderLayout.CENTER)
        }

        val splitter = JBSplitter(false, 0.50f).apply {
            firstComponent = JBScrollPane(endpointTable)
            secondComponent = detailPanel
        }

        add(headerPanel, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
    }

    private fun refreshModuleScopeOptions() {
        val prev = moduleScopeBox.selectedItem as? String
        moduleScopeBox.removeAllItems()
        moduleRootMap.clear()
        moduleScopeBox.addItem("默认（全项目）")

        val added = LinkedHashSet<String>()
        // 1. Add user-configured module mappings first
        val mappings = DocSyncSettings.getInstance(project).state.moduleMappings
            .filter { it.moduleOrPath.isNotBlank() }
        if (mappings.isNotEmpty()) {
            moduleScopeBox.addItem(GROUPED_SCOPE_LABEL)
        }
        for (m in mappings) {
            val name = m.moduleOrPath.trim()
            if (name.isNotEmpty() && added.add(name)) {
                moduleScopeBox.addItem(name)
            }
        }
        // 2. Auto-discover IDEA project modules and record their content root paths
        val modules = ModuleManager.getInstance(project).modules.sortedBy { it.name }
        for (m in modules) {
            val name = m.name.trim()
            if (name.isEmpty()) continue
            val rootPath = ModuleRootManager.getInstance(m).contentRoots.firstOrNull()?.path
            if (!rootPath.isNullOrBlank()) {
                moduleRootMap[name] = rootPath.replace('\\', '/').trimEnd('/')
            }
            if (added.add(name)) {
                moduleScopeBox.addItem(name)
            }
        }
        if (prev != null) {
            for (i in 0 until moduleScopeBox.itemCount) {
                if (moduleScopeBox.getItemAt(i) == prev) {
                    moduleScopeBox.selectedIndex = i
                    break
                }
            }
        }
    }

    private fun resolveTargetForName(selectedName: String): ResolvedTarget {
        val settings = DocSyncSettings.getInstance(project)
        val resolved = settings.resolveTarget(selectedName, selectedName)
        val mappedHasSrc = settings.state.moduleMappings.any {
            it.moduleOrPath.trim().equals(selectedName, ignoreCase = true) && it.srcDirOverride.isNotBlank()
        }
        val effectiveSrc = if (mappedHasSrc) {
            resolved.srcDir
        } else {
            moduleRootMap[selectedName] ?: run {
                val base = project.basePath
                val sub = if (!base.isNullOrBlank()) java.io.File(base, selectedName) else null
                if (sub != null && sub.isDirectory) sub.absolutePath else resolved.srcDir
            }
        }
        return ResolvedTarget(
            srcDir = effectiveSrc,
            apifoxModuleId = resolved.apifoxModuleId,
            apifoxTargetFolderId = resolved.apifoxTargetFolderId,
            matchedRule = selectedName
        )
    }

    private fun resolveSelectedScopeTarget(): ResolvedTarget? {
        if (moduleScopeBox.selectedIndex <= 0) return null
        val selectedName = moduleScopeBox.selectedItem as? String ?: return null
        if (selectedName == GROUPED_SCOPE_LABEL) return null
        return resolveTargetForName(selectedName)
    }

    private fun resolveModuleNameForFile(sourceFile: String): String {
        if (sourceFile.isBlank()) return ""
        val rawFile = java.io.File(sourceFile)
        val absFile = if (rawFile.isAbsolute) {
            rawFile
        } else {
            val base = project.basePath
            if (!base.isNullOrBlank()) java.io.File(base, sourceFile) else rawFile
        }
        val normFile = absFile.normalize().path.replace('\\', '/')
        // Longest module content-root prefix wins (handles parent/child multi-module Maven trees)
        var bestName = ""
        var bestLen = -1
        for ((modName, root) in moduleRootMap) {
            val normRoot = java.io.File(root).normalize().path.replace('\\', '/').trimEnd('/')
            if (normFile.startsWith("$normRoot/", ignoreCase = true) || normFile.equals(normRoot, ignoreCase = true)) {
                if (normRoot.length > bestLen) {
                    bestLen = normRoot.length
                    bestName = modName
                }
            }
        }
        return bestName
    }

    private fun runScan(gitDiffBase: String?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val selectedScope = moduleScopeBox.selectedItem as? String
        if (selectedScope == GROUPED_SCOPE_LABEL) {
            runGroupedModuleScan(gitDiffBase)
            return
        }
        val target = resolveSelectedScopeTarget()
        val scopeTag = target?.matchedRule?.let { " [$it]" }.orEmpty()
        val title = if (gitDiffBase == null) {
            "DocSync: 正在全量扫描接口漂移$scopeTag..."
        } else {
            "DocSync: 正在增量扫描 ($gitDiffBase)$scopeTag..."
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runCheckJson(project, gitDiffBase, target)
                val parsed = DriftReportParser.parse(res.stdout)
                ApplicationManager.getApplication().invokeLater {
                    if (DocSyncCliRunner.isNotFoundError(res) || DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync CLI 异常", res)
                        return@invokeLater
                    }
                    if (parsed == null) {
                        val err = res.stderr.ifBlank { res.stdout }.ifBlank { "扫描失败（退出码 ${res.exitCode}）" }
                        summaryLabel.text = "扫描失败，请查看「日志输出」或检查配置"
                        DocSyncToolWindowFactory.showOutput(project, err)
                        return@invokeLater
                    }
                    loadReport(parsed, scopeTag, target)
                }
            }
        })
    }

    private fun runGroupedModuleScan(gitDiffBase: String?) {
        val mappings = DocSyncSettings.getInstance(project).state.moduleMappings
            .map { it.moduleOrPath.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (mappings.isEmpty()) {
            DocSyncPlatformSupport.notifyInfo(project, "未配置多模块映射", "请先在 设置 → 工具 → DocSync 中配置多模块映射。")
            return
        }
        val title = if (gitDiffBase == null) {
            "DocSync: 正在按多模块映射分组全量扫描 (${mappings.size} 个模块)..."
        } else {
            "DocSync: 正在按多模块映射分组增量扫描 ($gitDiffBase)..."
        }

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                val mergedRows = mutableListOf<EndpointRow>()
                val moduleCounts = LinkedHashMap<String, Int>()
                var totalChecked = 0
                var totalBreaking = 0
                var totalWarning = 0
                var totalZombie = 0
                val errors = mutableListOf<String>()

                for ((idx, modName) in mappings.withIndex()) {
                    if (indicator.isCanceled) break
                    indicator.text = "正在扫描模块 (${idx + 1}/${mappings.size}): $modName..."
                    indicator.fraction = idx.toDouble() / mappings.size.toDouble()
                    val modTarget = resolveTargetForName(modName)
                    val res = DocSyncCliRunner.runCheckJson(project, gitDiffBase, modTarget)
                    if (DocSyncCliRunner.isNotFoundError(res) || DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                        ApplicationManager.getApplication().invokeLater {
                            DocSyncPlatformSupport.notifyCliError(project, "DocSync CLI 异常", res)
                        }
                        return
                    }
                    val parsed = DriftReportParser.parse(res.stdout)
                    if (parsed == null) {
                        val err = res.stderr.ifBlank { res.stdout }.ifBlank { "退出码 ${res.exitCode}" }
                        errors.add("[$modName] $err")
                        continue
                    }
                    totalChecked += parsed.checkedEndpoints
                    totalBreaking += parsed.breakingCount
                    totalWarning += parsed.warningCount
                    totalZombie += parsed.zombieCount
                    for (ep in parsed.endpoints) {
                        mergedRows.add(
                            EndpointRow(
                                drift = ep,
                                selected = !ep.isZombie,
                                moduleName = modName,
                                target = modTarget
                            )
                        )
                        moduleCounts[modName] = (moduleCounts[modName] ?: 0) + 1
                    }
                }
                indicator.fraction = 1.0

                val mergedReport = DriftReport(
                    checkedEndpoints = totalChecked,
                    driftedEndpoints = mergedRows.size,
                    breakingCount = totalBreaking,
                    warningCount = totalWarning,
                    zombieCount = totalZombie,
                    endpoints = mergedRows.map { it.drift }
                )

                ApplicationManager.getApplication().invokeLater {
                    currentReport = mergedReport
                    allRows.clear()
                    allRows.addAll(mergedRows)
                    rebuildModuleFilterOptions(moduleCounts)
                    applyFilters()
                    updateSummary(" [按映射分组 · ${mappings.size} 模块]")
                    if (visibleRows.isNotEmpty()) {
                        endpointTable.setRowSelectionInterval(0, 0)
                        renderSelectedDetail()
                    } else {
                        clearDetail()
                    }
                    if (errors.isNotEmpty()) {
                        DocSyncToolWindowFactory.appendOutput(
                            project,
                            "[GROUPED SCAN PARTIAL ERRORS]\n" + errors.joinToString("\n")
                        )
                    }
                }
            }
        })
    }

    private fun loadReport(report: DriftReport, scopeTag: String, scopeTarget: ResolvedTarget? = null) {
        currentReport = report
        allRows.clear()
        val moduleCounts = LinkedHashMap<String, Int>()
        for (ep in report.endpoints) {
            val modName = scopeTarget?.matchedRule ?: resolveModuleNameForFile(ep.sourceFile)
            if (modName.isNotEmpty()) {
                moduleCounts[modName] = (moduleCounts[modName] ?: 0) + 1
            }
            // Default-select non-zombie drifted endpoints for fast sync workflow
            allRows.add(EndpointRow(drift = ep, selected = !ep.isZombie, moduleName = modName, target = scopeTarget))
        }
        rebuildModuleFilterOptions(moduleCounts)
        applyFilters()
        updateSummary(scopeTag)
        if (visibleRows.isNotEmpty()) {
            endpointTable.setRowSelectionInterval(0, 0)
            renderSelectedDetail()
        } else {
            clearDetail()
        }
    }

    fun loadExternalReport(
        report: DriftReport,
        rows: List<DocSyncToolWindowFactory.ReportRowData>,
        scopeTag: String
    ) {
        currentReport = report
        allRows.clear()
        val moduleCounts = LinkedHashMap<String, Int>()
        for (item in rows) {
            val modName = item.moduleName.ifBlank {
                item.target?.matchedRule ?: resolveModuleNameForFile(item.drift.sourceFile)
            }
            if (modName.isNotEmpty()) {
                moduleCounts[modName] = (moduleCounts[modName] ?: 0) + 1
            }
            allRows.add(
                EndpointRow(
                    drift = item.drift,
                    selected = !item.drift.isZombie,
                    moduleName = modName,
                    target = item.target
                )
            )
        }
        rebuildModuleFilterOptions(moduleCounts)
        applyFilters()
        updateSummary(scopeTag)
        if (visibleRows.isNotEmpty()) {
            endpointTable.setRowSelectionInterval(0, 0)
            renderSelectedDetail()
        } else {
            clearDetail()
        }
    }

    private fun rebuildModuleFilterOptions(moduleCounts: Map<String, Int>) {
        suppressModuleFilterEvent = true
        try {
            moduleFilterBox.removeAllItems()
            moduleFilterBox.addItem("全部模块")
            for (modName in moduleCounts.keys.sorted()) {
                moduleFilterBox.addItem("$modName (${moduleCounts[modName]})")
            }
            moduleFilterBox.selectedIndex = 0
        } finally {
            suppressModuleFilterEvent = false
        }
    }

    private fun applyFilters() {
        val sevIdx = severityFilterBox.selectedIndex
        val sevFilter = when (sevIdx) {
            1 -> "BREAKING"
            2 -> "WARNING"
            3 -> "ZOMBIE"
            else -> null
        }
        val selectedModLabel = if (moduleFilterBox.selectedIndex > 0) {
            (moduleFilterBox.selectedItem as? String)?.substringBeforeLast(" (")?.trim()
        } else {
            null
        }
        val query = searchField.text.trim().lowercase()

        visibleRows.clear()
        for (row in allRows) {
            if (sevFilter != null && !row.drift.severity.equals(sevFilter, ignoreCase = true)) {
                continue
            }
            if (selectedModLabel != null && !row.moduleName.equals(selectedModLabel, ignoreCase = true)) {
                continue
            }
            if (query.isNotEmpty() && !row.drift.key.lowercase().contains(query)) {
                continue
            }
            visibleRows.add(row)
        }
        endpointTableModel.fireTableDataChanged()
        updateSelectionButtons()
        renderSelectedDetail()
    }

    private fun useChineseUi(): Boolean {
        val lang = DocSyncSettings.getInstance(project).state.uiLang.trim().lowercase()
        return when (lang) {
            "zh" -> true
            "en" -> false
            else -> java.util.Locale.getDefault().language.equals("zh", ignoreCase = true)
        }
    }

    private fun localizeSeverity(sev: String): String {
        val up = sev.uppercase()
        if (!useChineseUi()) return up
        return when (up) {
            "BREAKING" -> "破坏性"
            "WARNING" -> "警告"
            "ZOMBIE" -> "僵尸接口"
            "SYNCED" -> "已同步"
            else -> up
        }
    }

    private fun localizeChangeType(changeType: String): String {
        if (!useChineseUi()) return changeType
        return when (changeType.lowercase()) {
            "added" -> "新增字段"
            "removed" -> "移除字段"
            "type_changed" -> "类型变更"
            "required_changed" -> "必填变更"
            "missing_in_doc" -> "文档缺失"
            "missing_in_code" -> "代码已删"
            "path_param_name" -> "路径参数差异"
            "description_changed" -> "说明变更"
            else -> changeType
        }
    }

    private fun localizeDriftMessage(item: com.docsync.jetbrains.cli.DriftItem): String {
        if (!useChineseUi()) return item.message
        val msg = item.message
        return when (item.changeType.lowercase()) {
            "type_changed" -> {
                if (item.oldType.isNotBlank() || item.newType.isNotBlank()) {
                    "类型变更：${item.oldType} → ${item.newType}"
                } else {
                    msg.replace("type changed", "类型变更", ignoreCase = true)
                }
            }
            "added" -> {
                when {
                    msg.contains("required", ignoreCase = true) -> "代码新增必填字段，文档缺失"
                    msg.contains("missing in doc", ignoreCase = true) -> "代码新增，文档缺失"
                    else -> "代码新增字段，文档未记录"
                }
            }
            "removed" -> {
                when {
                    msg.contains("removed from code", ignoreCase = true) -> "代码中已移除（文档仍保留）"
                    else -> "文档存在但代码中已移除"
                }
            }
            "required_changed" -> {
                when {
                    msg.contains("optional -> required", ignoreCase = true) ||
                        msg.contains("false -> true", ignoreCase = true) -> "必填性变更：可选 → 必填"
                    msg.contains("required -> optional", ignoreCase = true) ||
                        msg.contains("true -> false", ignoreCase = true) -> "必填性变更：必填 → 可选"
                    else -> msg.replace("required changed", "必填性变更", ignoreCase = true)
                }
            }
            "missing_in_doc" -> "代码中存在此接口，文档中缺失"
            "missing_in_code" -> "文档中存在此接口，代码中未找到（疑似僵尸接口）"
            "path_param_name" -> msg.replace("path param name changed", "路径参数名不一致", ignoreCase = true)
            "description_changed" -> msg
                .replace("description changed", "说明变更", ignoreCase = true)
                .replace("description added in code", "代码新增说明", ignoreCase = true)
            else -> msg
        }
    }

    private fun updateSummary(scopeTag: String = "") {
        val r = currentReport ?: return
        summaryLabel.text = if (r.driftedEndpoints == 0) {
            "✓ 已扫描 ${r.checkedEndpoints} 个接口$scopeTag，全部与文档一致！"
        } else if (useChineseUi()) {
            "已扫描 ${r.checkedEndpoints} 个接口$scopeTag · 漂移 ${r.driftedEndpoints} 个（破坏性: ${r.breakingCount} | 警告: ${r.warningCount} | 僵尸: ${r.zombieCount}）"
        } else {
            "已扫描 ${r.checkedEndpoints} 个接口$scopeTag · 漂移 ${r.driftedEndpoints} 个（Breaking: ${r.breakingCount} | Warning: ${r.warningCount} | Zombie: ${r.zombieCount}）"
        }
    }

    private fun updateSelectionButtons() {
        val count = allRows.count { it.selected && !it.drift.isZombie }
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured()
        val disabledReason = settings.syncDisabledReason()

        syncSelectedBtn.text = "同步已勾选 ($count)"
        syncSelectedBtn.isEnabled = count > 0 && canSync
        syncSelectedBtn.toolTipText = when {
            !canSync -> disabledReason ?: "当前文档源不支持直接同步"
            count == 0 -> "请先勾选至少一个非僵尸接口"
            else -> "增量同步已勾选的 $count 个接口到 $platformName"
        }
        previewSelectedBtn.isEnabled = count > 0

        val selectable = visibleRows.filter { !it.drift.isZombie }
        val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
        toggleSelectAllBtn.text = if (allSelected) "取消全选" else "全选"
        toggleSelectAllBtn.icon = if (allSelected) AllIcons.Actions.Unselectall else AllIcons.Actions.Selectall
        toggleSelectAllBtn.isEnabled = selectable.isNotEmpty()
    }

    private fun selectedVisibleRow(): EndpointRow? {
        val idx = endpointTable.selectedRow
        if (idx < 0 || idx >= visibleRows.size) return null
        return visibleRows[idx]
    }

    private fun renderSelectedDetail() {
        val row = selectedVisibleRow()
        if (row == null) {
            clearDetail()
            return
        }
        val ep = row.drift
        val modTag = if (row.moduleName.isNotBlank()) "  (${row.moduleName})" else ""
        detailTitleLabel.text = "${ep.method} ${ep.path}$modTag  [${localizeSeverity(if (row.synced) "SYNCED" else ep.severity)}]  (${ep.items.size} 处差异)"
        detailTitleLabel.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured()
        val disabledReason = settings.syncDisabledReason()

        detailJumpBtn.isEnabled = !ep.isZombie
        detailCopyPathBtn.isEnabled = true
        detailSyncOneBtn.isEnabled = !ep.isZombie && canSync
        detailSyncOneBtn.toolTipText = when {
            ep.isZombie -> "僵尸接口无法从代码生成同步补丁"
            !canSync -> disabledReason ?: "当前文档源不支持直接同步"
            else -> "增量同步此接口到 $platformName"
        }
        detailPreviewOneBtn.isEnabled = !ep.isZombie
        detailDiffBtn.isEnabled = true

        detailTableModel.rowCount = 0
        for (item in ep.items) {
            detailTableModel.addRow(
                arrayOf(
                    localizeSeverity(item.severity),
                    localizeChangeType(item.changeType),
                    item.path.ifBlank { "-" },
                    localizeDriftMessage(item)
                )
            )
        }
    }

    private fun clearDetail() {
        detailTitleLabel.text = "选择左侧任意接口查看漂移明细"
        detailTitleLabel.cursor = Cursor.getDefaultCursor()
        detailJumpBtn.isEnabled = false
        detailCopyPathBtn.isEnabled = false
        detailSyncOneBtn.isEnabled = false
        detailPreviewOneBtn.isEnabled = false
        detailDiffBtn.isEnabled = false
        detailTableModel.rowCount = 0
    }

    private fun copyPathToClipboard(text: String) {
        CopyPasteManager.getInstance().setContents(StringSelection(text))
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification("已复制到剪贴板", text, NotificationType.INFORMATION)
            .notify(project)
    }

    private fun ignoreEndpoint(endpointKey: String) {
        val (ok, msg) = DocSyncIgnoreWriter.addIgnoredEndpoint(project, endpointKey)
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification(
                if (ok) "已加入忽略规则" else "写入忽略规则失败",
                msg,
                if (ok) NotificationType.INFORMATION else NotificationType.ERROR
            )
            .notify(project)
        if (ok) {
            allRows.removeAll { it.drift.key.equals(endpointKey, ignoreCase = true) }
            applyFilters()
        }
    }

    private fun ignoreFieldPattern(pattern: String) {
        val (ok, msg) = DocSyncIgnoreWriter.addIgnoredField(project, pattern)
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification(
                if (ok) "已加入忽略规则" else "写入忽略规则失败",
                msg,
                if (ok) NotificationType.INFORMATION else NotificationType.ERROR
            )
            .notify(project)
        if (ok) {
            val isWildcard = pattern.startsWith("*.")
            val suffix = pattern.removePrefix("*.")
            val iter = allRows.listIterator()
            while (iter.hasNext()) {
                val row = iter.next()
                val remaining = row.drift.items.filterNot { item ->
                    val p = item.path
                    if (isWildcard) {
                        p == suffix || p.endsWith(".$suffix") || p.endsWith("[].$suffix")
                    } else {
                        p.equals(pattern, ignoreCase = true)
                    }
                }
                if (remaining.isEmpty()) {
                    iter.remove()
                } else if (remaining.size != row.drift.items.size) {
                    iter.set(row.copy(drift = row.drift.copy(items = remaining)))
                }
            }
            applyFilters()
        }
    }

    private fun syncSelectedEndpoints() {
        val selectedRows = allRows.filter { it.selected && !it.drift.isZombie }
        if (selectedRows.isEmpty()) return
        val grouped = selectedRows.groupBy { it.target }
        if (grouped.size > 1 || (grouped.size == 1 && grouped.keys.first() != null && resolveSelectedScopeTarget() == null)) {
            syncGroupedRowsWithConfirm(grouped)
            return
        }
        syncEndpointsWithConfirm(selectedRows.map { it.drift.key })
    }

    private fun describePlatformTarget(
        settings: DocSyncSettings,
        target: ResolvedTarget?
    ): List<String> {
        val s = settings.state
        val platformKey = settings.activePlatformKey()
        val lines = mutableListOf<String>()
        when (platformKey) {
            "apifox" -> {
                val modId = target?.apifoxModuleId?.ifBlank { null } ?: s.apifoxModuleId
                val folderId = target?.apifoxTargetFolderId?.ifBlank { null } ?: s.apifoxTargetFolderId
                if (s.apifoxProjectId.isNotBlank()) lines.add("Apifox 项目 ID：${s.apifoxProjectId}")
                if (modId.isNotBlank()) lines.add("Apifox 模块 ID：$modId")
                if (folderId.isNotBlank()) lines.add("Apifox 目标目录：$folderId")
            }
            "postman" -> {
                val folder = target?.apifoxTargetFolderId?.ifBlank { null } ?: s.postmanTargetFolder
                if (s.postmanCollection.isNotBlank()) lines.add("Postman Collection：${s.postmanCollection}")
                if (folder.isNotBlank()) lines.add("Postman 目标目录：$folder")
            }
            "yapi" -> {
                val proj = target?.apifoxModuleId?.ifBlank { null } ?: s.yapiProjectId
                val cat = target?.apifoxTargetFolderId?.ifBlank { null } ?: s.yapiCat
                if (s.yapiUrl.isNotBlank()) lines.add("YApi 服务地址：${s.yapiUrl}")
                if (proj.isNotBlank()) lines.add("YApi 项目 ID：$proj")
                if (cat.isNotBlank()) lines.add("YApi 目标分类：$cat")
                if (s.yapiMerge.isNotBlank()) lines.add("YApi 合并策略：${s.yapiMerge}")
            }
            "apipost" -> {
                val folder = target?.apifoxTargetFolderId?.ifBlank { null } ?: s.apipostTargetFolder
                if (s.apipostProjectId.isNotBlank()) lines.add("ApiPost 项目 ID：${s.apipostProjectId}")
                if (folder.isNotBlank()) lines.add("ApiPost 目标目录：$folder")
            }
            "spec" -> {
                if (s.specPath.isNotBlank()) lines.add("本地 OpenAPI 文件：${s.specPath}")
            }
        }
        return lines
    }

    private fun syncGroupedRowsWithConfirm(grouped: Map<ResolvedTarget?, List<EndpointRow>>) {
        val totalCount = grouped.values.sumOf { it.size }
        val settings = DocSyncSettings.getInstance(project)
        val s = settings.state
        val platformName = settings.activePlatformDisplayName()
        val platformKey = settings.activePlatformKey()
        val summary = buildString {
            appendLine("确认按多模块映射分组，将以下 $totalCount 个接口安全增量同步到 $platformName？")
            appendLine()
            for ((target, rows) in grouped) {
                val label = target?.matchedRule ?: "默认模块"
                val dest = when (platformKey) {
                    "apifox" -> "Apifox 模块: ${target?.apifoxModuleId?.ifBlank { null } ?: s.apifoxModuleId.ifBlank { "默认" }}"
                    "postman" -> "Postman 目录: ${target?.apifoxTargetFolderId?.ifBlank { null } ?: s.postmanTargetFolder.ifBlank { "根目录" }}"
                    "yapi" -> "YApi 分类: ${target?.apifoxTargetFolderId?.ifBlank { null } ?: s.yapiCat.ifBlank { "默认" }}"
                    "apipost" -> "ApiPost 目录: ${target?.apifoxTargetFolderId?.ifBlank { null } ?: s.apipostTargetFolder.ifBlank { "默认" }}"
                    else -> platformName
                }
                appendLine("  • [$label] ${rows.size} 个接口 → $dest")
            }
            appendLine()
            for (line in describePlatformTarget(settings, null)) {
                appendLine(line)
            }
            appendLine("（将按模块自动分组同步，不会覆盖 $platformName 中未改动的接口）")
        }
        val choice = Messages.showYesNoDialog(
            project,
            summary,
            "确认分组增量同步到 $platformName",
            "确认同步",
            "取消",
            Messages.getQuestionIcon()
        )
        if (choice != Messages.YES) return
        DocSyncPlatformSupport.saveAllDocumentsNow()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在分组同步 $totalCount 个接口到 $platformName...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                val entries = grouped.entries.toList()
                val syncedRows = mutableListOf<EndpointRow>()
                val failedLogs = mutableListOf<String>()
                for ((idx, entry) in entries.withIndex()) {
                    if (indicator.isCanceled) break
                    val (target, rows) = entry
                    val label = target?.matchedRule ?: "默认"
                    indicator.text = "正在同步模块 (${idx + 1}/${entries.size}): $label (${rows.size} 个接口)..."
                    indicator.fraction = idx.toDouble() / entries.size.toDouble()
                    val res = DocSyncCliRunner.runPatchMultiple(
                        project = project,
                        endpointFilters = rows.map { it.drift.key },
                        syncTarget = true,
                        dryRun = false,
                        target = target
                    )
                    if (res.exitCode == 0) {
                        syncedRows.addAll(rows)
                    } else {
                        failedLogs.add("[$label] ${res.stderr.ifBlank { res.stdout }}")
                    }
                }
                indicator.fraction = 1.0
                ApplicationManager.getApplication().invokeLater {
                    for (r in syncedRows) {
                        r.synced = true
                        r.selected = false
                    }
                    endpointTableModel.fireTableDataChanged()
                    updateSelectionButtons()
                    if (failedLogs.isEmpty()) {
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification("DocSync 分组同步成功", "已按模块映射成功同步 ${syncedRows.size} 个接口到 $platformName。", NotificationType.INFORMATION)
                            .notify(project)
                        summaryLabel.text = "✓ 已分组同步 ${syncedRows.size} 个接口到 $platformName"
                    } else {
                        DocSyncToolWindowFactory.showOutput(
                            project,
                            "[GROUPED SYNC PARTIAL FAILURE]\n成功 ${syncedRows.size} 个，失败模块：\n" + failedLogs.joinToString("\n")
                        )
                    }
                }
            }
        })
    }

    private fun previewSelectedEndpoints() {
        val keys = allRows.filter { it.selected && !it.drift.isZombie }.map { it.drift.key }
        if (keys.isEmpty()) return
        previewEndpoints(keys, "已勾选 ${keys.size} 个接口")
    }

    private fun syncEndpointsWithConfirm(
        endpointKeys: List<String>,
        explicitTarget: ResolvedTarget? = null
    ) {
        val target = explicitTarget ?: resolveSelectedScopeTarget()
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()

        val previewList = endpointKeys.take(8).joinToString("\n") { "  • $it" } +
            if (endpointKeys.size > 8) "\n  ... 等共 ${endpointKeys.size} 个接口" else ""

        val targetInfo = buildString {
            appendLine("确认将以下 ${endpointKeys.size} 个接口安全增量同步到 $platformName？")
            appendLine()
            appendLine(previewList)
            appendLine()
            for (line in describePlatformTarget(settings, target)) {
                appendLine(line)
            }
            appendLine("（仅增量更新选中接口，不会覆盖 $platformName 中未改动的接口）")
        }

        val choice = Messages.showYesNoDialog(
            project,
            targetInfo,
            "确认增量同步到 $platformName",
            "确认同步",
            "取消",
            Messages.getQuestionIcon()
        )
        if (choice != Messages.YES) return
        DocSyncPlatformSupport.saveAllDocumentsNow()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在同步 ${endpointKeys.size} 个接口到 $platformName...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在生成补丁并增量同步 ${endpointKeys.size} 个接口到 $platformName..."
                val res = DocSyncCliRunner.runPatchMultiple(
                    project = project,
                    endpointFilters = endpointKeys,
                    syncTarget = true,
                    dryRun = false,
                    target = target
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        val detail = res.stderr.ifBlank { "已成功同步 ${endpointKeys.size} 个接口到 $platformName。" }
                        NotificationGroupManager.getInstance()
                            .getNotificationGroup("DocSync Notifications")
                            .createNotification("DocSync 批量同步成功", detail, NotificationType.INFORMATION)
                            .notify(project)
                        DocSyncToolWindowFactory.appendOutput(
                            project,
                            "[BATCH SYNC OK] (${endpointKeys.size} endpoints → $platformName)\n$detail\n"
                        )
                        // Fast local status update instead of blocking on a full re-scan
                        val syncedSet = endpointKeys.toSet()
                        for (row in allRows) {
                            if (row.drift.key in syncedSet) {
                                row.synced = true
                                row.selected = false
                            }
                        }
                        endpointTableModel.fireTableDataChanged()
                        updateSelectionButtons()
                        summaryLabel.text = "✓ 已同步 ${endpointKeys.size} 个接口到 $platformName（可点击「全量扫描」随时刷新）"
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 批量同步失败", res)
                        val err = res.stderr.ifBlank { res.stdout }
                        DocSyncToolWindowFactory.appendOutput(project, "[BATCH SYNC FAILED]\n$err\n")
                    }
                }
            }
        })
    }

    private fun previewEndpoints(
        endpointKeys: List<String>,
        titleLabel: String,
        explicitTarget: ResolvedTarget? = null
    ) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val target = explicitTarget ?: resolveSelectedScopeTarget()
        val canSync = DocSyncSettings.getInstance(project).isSyncTargetConfigured()
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在生成 $titleLabel OpenAPI 补丁...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runPatchMultiple(
                    project = project,
                    endpointFilters = endpointKeys,
                    syncTarget = false,
                    target = target
                )
                ApplicationManager.getApplication().invokeLater {
                    if (res.exitCode == 0) {
                        PatchPreviewDialog(
                            project = project,
                            titleLabel = titleLabel,
                            patchJson = res.stdout,
                            onConfirmSync = if (canSync) {
                                { syncEndpointsWithConfirm(endpointKeys, explicitTarget = target) }
                            } else {
                                null
                            }
                        ).show()
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 生成补丁失败", res)
                    }
                }
            }
        })
    }

    private data class EndpointRow(
        val drift: EndpointDrift,
        var selected: Boolean,
        var synced: Boolean = false,
        val moduleName: String = "",
        val target: ResolvedTarget? = null
    )

    companion object {
        private const val GROUPED_SCOPE_LABEL = "按多模块映射分组扫描"
    }

    private inner class EndpointTableModel : AbstractTableModel() {
        private val cols = arrayOf("选", "级别", "Method", "接口路径", "差异数")

        override fun getRowCount(): Int = visibleRows.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]

        override fun getColumnClass(columnIndex: Int): Class<*> =
            if (columnIndex == 0) java.lang.Boolean::class.java else String::class.java

        override fun isCellEditable(rowIndex: Int, columnIndex: Int): Boolean {
            if (columnIndex != 0) return false
            val row = visibleRows.getOrNull(rowIndex) ?: return false
            return !row.drift.isZombie
        }

        override fun getValueAt(rowIndex: Int, columnIndex: Int): Any {
            val row = visibleRows[rowIndex]
            return when (columnIndex) {
                0 -> row.selected && !row.drift.isZombie
                1 -> localizeSeverity(if (row.synced) "SYNCED" else row.drift.severity)
                2 -> row.drift.method
                3 -> row.drift.path
                4 -> if (row.synced) "已同步" else "${row.drift.items.size} 项"
                else -> ""
            }
        }

        override fun setValueAt(aValue: Any?, rowIndex: Int, columnIndex: Int) {
            if (columnIndex == 0 && aValue is Boolean) {
                val row = visibleRows.getOrNull(rowIndex) ?: return
                if (!row.drift.isZombie) {
                    row.selected = aValue
                    fireTableCellUpdated(rowIndex, columnIndex)
                    updateSelectionButtons()
                }
            }
        }
    }

    private class SeverityCellRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable?,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            if (!isSelected) {
                foreground = when (value?.toString()?.uppercase()) {
                    "BREAKING", "破坏性" -> JBColor(Color(0xC62828), Color(0xFF6B68))
                    "WARNING", "警告" -> JBColor(Color(0xB26A00), Color(0xFFC66D))
                    "SYNCED", "已同步" -> JBColor(Color(0x2E7D32), Color(0x6AAB73))
                    "ZOMBIE", "僵尸接口" -> JBColor.GRAY
                    else -> table?.foreground ?: JBColor.foreground()
                }
            }
            font = font.deriveFont(Font.BOLD)
            return c
        }
    }

    private class MethodCellRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable?,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            if (!isSelected) {
                foreground = when (value?.toString()?.uppercase()) {
                    "GET" -> JBColor(Color(0x2E7D32), Color(0x6AAB73))
                    "POST" -> JBColor(Color(0x1565C0), Color(0x589DF6))
                    "PUT", "PATCH" -> JBColor(Color(0xB26A00), Color(0xFFC66D))
                    "DELETE" -> JBColor(Color(0xC62828), Color(0xFF6B68))
                    else -> table?.foreground ?: JBColor.foreground()
                }
            }
            font = font.deriveFont(Font.BOLD)
            return c
        }
    }
}
