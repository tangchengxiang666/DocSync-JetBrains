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
import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.ActionPlaces
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.actionSystem.ToggleAction
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ModuleRootManager
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.ui.popup.PopupStep
import com.intellij.openapi.ui.popup.util.BaseListPopupStep
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.ColoredTableCellRenderer
import com.intellij.ui.JBColor
import com.intellij.ui.OnePixelSplitter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentFactory
import com.intellij.ui.content.ContentManagerEvent
import com.intellij.ui.content.ContentManagerListener
import com.intellij.ui.table.JBTable
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.Point
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.awt.event.ActionEvent
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.swing.AbstractAction
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.ButtonGroup
import javax.swing.Icon
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JMenu
import javax.swing.JMenuItem
import javax.swing.JPanel
import javax.swing.JPopupMenu
import javax.swing.JRadioButtonMenuItem
import javax.swing.JTable
import javax.swing.JToggleButton
import javax.swing.KeyStroke
import javax.swing.ListSelectionModel
import javax.swing.SwingConstants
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
            lineWrap = false
            wrapStyleWord = true
            font = resolveMonoFont()
            border = JBUI.Borders.empty(6, 8)
            text = "点击「全量扫描」或切换「增量扫描」查看可视化接口比对清单，或在 Controller 方法行号旁点击 DocSync 图标进行单接口同步。\n"
        }
        val logScroll = JBScrollPane(logArea).apply {
            border = JBUI.Borders.empty()
        }
        val logState = LogPanelState(logArea, logScroll)
        logStates[project] = logState

        val boardPanel = DriftBoardPanel(project)
        boardPanels[project] = boardPanel
        val logPanel = createLogPanel(project, logState)

        Disposer.register(toolWindow.disposable) {
            logStates.remove(project)
            boardPanels.remove(project)
            logContents.remove(project)
        }

        val cf = ContentFactory.getInstance()
        val boardContent = cf.createContent(boardPanel, BOARD_TAB_TITLE, false)
        val logContent = cf.createContent(logPanel, LOG_TAB_TITLE, false)
        logContents[project] = logContent
        toolWindow.contentManager.addContent(boardContent)
        toolWindow.contentManager.addContent(logContent)
        toolWindow.contentManager.addContentManagerListener(object : ContentManagerListener {
            override fun selectionChanged(event: ContentManagerEvent) {
                if (event.content == logContent && event.operation == ContentManagerEvent.ContentOperation.add) {
                    logContent.displayName = LOG_TAB_TITLE
                }
            }
        })
    }

    private fun resolveMonoFont(): Font {
        val scheme = EditorColorsManager.getInstance().globalScheme
        val size = scheme.editorFontSize.coerceAtLeast(12)
        return Font(scheme.editorFontName, Font.PLAIN, size)
    }

    private fun createLogPanel(project: Project, state: LogPanelState): JPanel {
        val group = DefaultActionGroup().apply {
            add(object : DumbAwareAction("清空日志", "清空当前输出日志", AllIcons.Actions.GC) {
                override fun actionPerformed(e: AnActionEvent) {
                    state.area.text = ""
                }
            })
            add(object : ToggleAction("自动换行", "切换日志软换行", AllIcons.Actions.ToggleSoftWrap) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = state.area.lineWrap
                override fun setSelected(e: AnActionEvent, selected: Boolean) {
                    state.area.lineWrap = selected
                    state.area.wrapStyleWord = selected
                }
            })
            add(object : ToggleAction("自动滚动到底部", "追加日志时自动滚动到底部", AllIcons.RunConfigurations.Scroll_down) {
                override fun getActionUpdateThread(): ActionUpdateThread = ActionUpdateThread.EDT
                override fun isSelected(e: AnActionEvent): Boolean = state.autoScroll
                override fun setSelected(e: AnActionEvent, selected: Boolean) {
                    state.autoScroll = selected
                    if (selected) {
                        state.scrollToBottom()
                    }
                }
            })
            add(object : DumbAwareAction("复制全部日志", "复制当前日志内容到剪贴板", AllIcons.Actions.Copy) {
                override fun actionPerformed(e: AnActionEvent) {
                    CopyPasteManager.getInstance().setContents(StringSelection(state.area.text))
                    DocSyncPlatformSupport.notifyInfo(project, "已复制日志", "已将日志输出复制到剪贴板。")
                }
            })
        }
        val toolbar = ActionManager.getInstance().createActionToolbar(ActionPlaces.TOOLWINDOW_CONTENT, group, false)
        val panel = JPanel(BorderLayout())
        toolbar.targetComponent = panel
        toolbar.component.border = JBUI.Borders.customLineRight(JBColor.border())
        panel.add(toolbar.component, BorderLayout.WEST)
        panel.add(state.scrollPane, BorderLayout.CENTER)
        return panel
    }

    private class LogPanelState(
        val area: JBTextArea,
        val scrollPane: JBScrollPane,
        var autoScroll: Boolean = true
    ) {
        fun scrollToBottom() {
            if (!autoScroll) return
            area.caretPosition = area.document.length
        }
    }

    data class ReportRowData(
        val drift: EndpointDrift,
        val moduleName: String = "",
        val target: ResolvedTarget? = null
    )

    companion object {
        private const val BOARD_TAB_TITLE = "接口比对"
        private const val LOG_TAB_TITLE = "日志输出"
        private const val LOG_TAB_ALERT_TITLE = "日志输出 (!)"

        private val logStates = ConcurrentHashMap<Project, LogPanelState>()
        private val boardPanels = ConcurrentHashMap<Project, DriftBoardPanel>()
        private val logContents = ConcurrentHashMap<Project, Content>()

        fun showReport(
            project: Project,
            report: DriftReport,
            rows: List<ReportRowData>,
            scopeTag: String = "",
            configSnapshot: DocSyncConfigSnapshot? = null
        ) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            tw?.show {
                val boardContent = tw.contentManager.findContent(BOARD_TAB_TITLE)
                if (boardContent != null) {
                    tw.contentManager.setSelectedContent(boardContent)
                }
                boardPanels[project]?.loadExternalReport(report, rows, scopeTag, configSnapshot)
            }
        }

        fun selectLogTab(project: Project) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync") ?: return
            val logContent = logContents[project]
                ?: tw.contentManager.findContent(LOG_TAB_TITLE)
                ?: tw.contentManager.findContent(LOG_TAB_ALERT_TITLE)
                ?: return
            logContent.displayName = LOG_TAB_TITLE
            tw.contentManager.setSelectedContent(logContent)
        }

        fun showOutput(project: Project, text: String) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            tw?.show {
                logStates[project]?.let {
                    it.area.text = text
                    it.scrollToBottom()
                }
                selectLogTab(project)
            }
        }

        fun appendOutput(project: Project, text: String, highlightLogTab: Boolean = false) {
            val tw = ToolWindowManager.getInstance(project).getToolWindow("DocSync")
            val apply = {
                logStates[project]?.let {
                    it.area.append("\n$text")
                    it.scrollToBottom()
                }
                if (highlightLogTab) {
                    val logContent = logContents[project]
                    if (logContent != null && tw?.contentManager?.selectedContent != logContent) {
                        logContent.displayName = LOG_TAB_ALERT_TITLE
                    }
                }
            }
            if (tw != null && tw.isVisible) {
                ApplicationManager.getApplication().invokeLater {
                    if (!project.isDisposed) apply()
                }
            } else {
                tw?.show { apply() }
            }
        }
    }
}

private enum class ScanMode(val shortLabel: String, val fullLabel: String, val icon: Icon) {
    FULL("全量扫描", "全量扫描（全部源码）", AllIcons.Actions.Find),
    INCREMENTAL("增量扫描", "增量扫描 (git diff)", AllIcons.Vcs.Branch)
}

private enum class SeverityFilter {
    ALL, BREAKING, WARNING, ZOMBIE
}

private data class BoundReportContext(
    val generation: Int,
    val scopeName: String?,
    val snapshot: DocSyncConfigSnapshot
) {
    val stateSnapshot: DocSyncSettings.State get() = snapshot.stateSnapshot
    val stateFingerprint: String get() = snapshot.stateFingerprint
}

private class DriftBoardPanel(private val project: Project) : JPanel(BorderLayout()) {

    private val scanGeneration = AtomicInteger(0)
    private val rowIdGenerator = AtomicLong(1)

    private var currentReport: DriftReport? = null
    private var boundContext: BoundReportContext? = null
    private var activeScanScopeName: String? = null
    private var lastScopeTag: String = ""
    private var lastScanMode: ScanMode = ScanMode.FULL
    private var lastScanError: String? = null
    private var reportIncompleteReason: String? = null
    private var reportCanceled: Boolean = false
    private var reportStaleReason: String? = null
    private var isScanning: Boolean = false
    private var userOrientationOverride: Boolean? = null
    private var suppressScopeEvent: Boolean = false

    private val allRows = mutableListOf<EndpointRow>()
    private val visibleRows = mutableListOf<EndpointRow>()
    private var activeSeverityFilter: SeverityFilter = SeverityFilter.ALL

    // Top bar controls
    private val scanRunBtn = createCompactButton("全量扫描", AllIcons.Actions.Find)
    private val scanModeDropBtn = createIconOnlyButton(
        AllIcons.General.ArrowDown,
        "切换扫描方式（全量扫描 / 增量扫描）",
        "切换扫描方式"
    )
    private val scopePrefixLabel = JBLabel("范围:").apply {
        font = JBFont.small()
        foreground = UIUtil.getContextHelpForeground()
        border = JBUI.Borders.emptyRight(4)
    }
    private val moduleScopeBox = ComboBox<String>().apply {
        toolTipText = "扫描范围：决定本次扫描哪些模块及同步目标路由"
        accessibleContext.accessibleName = "扫描范围"
    }
    private val moduleRootMap = LinkedHashMap<String, String>()
    private val syncSelectedBtn = createCompactButton("同步 (0)", AllIcons.Actions.Upload)
    private val previewSelectedBtn = createIconOnlyButton(
        AllIcons.Actions.Preview,
        "预览已勾选接口补丁",
        "预览已勾选补丁"
    )
    private val toggleSplitBtn = createIconOnlyButton(
        AllIcons.Actions.SplitVertically,
        "切换左右 / 上下分栏",
        "切换分栏方向"
    )
    private val settingsBtn = createIconOnlyButton(
        AllIcons.General.Settings,
        "打开 DocSync 设置",
        "打开设置"
    )
    private val topOverflowBtn = createIconOnlyButton(
        AllIcons.Actions.More,
        "更多操作（扫描范围 / 预览 / 分栏 / 全选 / 设置）",
        "更多操作"
    ).apply { isVisible = false }
    private val targetBadgeBtn = JButton().apply {
        isFocusPainted = false
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
        horizontalAlignment = SwingConstants.LEFT
        font = JBFont.small()
        border = BorderFactory.createCompoundBorder(
            BorderFactory.createLineBorder(JBColor.border(), 1, true),
            JBUI.Borders.empty(2, 8)
        )
        isContentAreaFilled = true
        accessibleContext.accessibleName = "当前同步目标状态，点击打开设置"
    }

    // Filter bar controls
    private val searchField = SearchTextField(false).apply {
        textEditor.emptyText.text = "搜索方法 / 路径 / 模块 / 字段…"
        toolTipText = "结果筛选：按方法、路径、模块或差异字段过滤当前扫描结果 (Ctrl+F)"
    }
    private val filterAllBtn = createFilterChip("全部 0", SeverityFilter.ALL)
    private val filterBreakingBtn = createFilterChip("破坏性 0", SeverityFilter.BREAKING)
    private val filterWarningBtn = createFilterChip("警告 0", SeverityFilter.WARNING)
    private val filterZombieBtn = createFilterChip("僵尸 0", SeverityFilter.ZOMBIE)
    private val moduleFilterBox = ComboBox(arrayOf("全部模块")).apply {
        toolTipText = "结果筛选：按所属模块过滤当前列表"
        accessibleContext.accessibleName = "结果模块筛选"
    }
    private var suppressModuleFilterEvent = false
    private val toggleSelectAllBtn = createCompactButton("全选", AllIcons.Actions.Selectall)
    private val clearFilterLink = ActionLink("清除筛选") { resetFilters() }.apply {
        isVisible = false
        font = JBFont.small()
    }

    // Status bar controls
    private val summaryLabel = JBLabel("尚未扫描 — 点击「全量扫描」或切换「增量扫描」").apply {
        font = JBFont.small()
        foreground = UIUtil.getContextHelpForeground()
    }
    private val hiddenSelectedLabel = JBLabel("").apply {
        isVisible = false
        font = JBFont.small().asBold()
        foreground = JBColor(Color(0xB26A00), Color(0xFFC66D))
        icon = AllIcons.General.Warning
    }
    private val retryLink = ActionLink("重新扫描") { runScanWithCurrentMode() }.apply {
        isVisible = false
        font = JBFont.small()
    }
    private val openLogLink = ActionLink("查看日志") {
        DocSyncToolWindowFactory.selectLogTab(project)
    }.apply {
        isVisible = false
        font = JBFont.small()
    }
    private val keyboardHintLabel = JBLabel("Space 勾选 · Enter/F4 跳源码 · Ctrl+D 对比 · Ctrl+F 搜索").apply {
        font = JBFont.small()
        foreground = UIUtil.getContextHelpForeground()
    }

    // Left table
    private val endpointTableModel = EndpointTableModel()
    private val endpointTable = JBTable(endpointTableModel).apply {
        setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
        rowHeight = JBUI.scale(28)
        setShowGrid(false)
        intercellSpacing = JBUI.size(0, 1)
        tableHeader.reorderingAllowed = false
        configureEndpointColumns(this)
    }

    // Right detail panel
    private val detailMethodBadge = JBLabel("").apply {
        font = JBFont.label().asBold()
        border = JBUI.Borders.emptyRight(6)
        isVisible = false
    }
    private val detailPathComponent = object : SimpleColoredComponent() {
        override fun getMinimumSize(): Dimension {
            val superMin = super.getMinimumSize()
            return Dimension(0, superMin.height)
        }
    }.apply {
        isOpaque = false
        ipad = JBUI.emptyInsets()
        append("选择左侧任意接口查看漂移明细", SimpleTextAttributes.GRAYED_ATTRIBUTES)
    }
    private val detailMetaLabel = object : JBLabel("") {
        override fun getMinimumSize(): Dimension {
            val superMin = super.getMinimumSize()
            return Dimension(0, superMin.height)
        }

        override fun updateUI() {
            super.updateUI()
            foreground = UIUtil.getLabelForeground()
        }
    }.apply {
        font = JBFont.small()
        foreground = UIUtil.getLabelForeground()
        horizontalAlignment = SwingConstants.LEFT
    }
    private var currentDetailRawPath: String? = null
    private var filterBarPanel: JPanel? = null
    private var detailHeaderPanel: DetailHeaderPanel? = null
    private val detailJumpBtn = createIconOnlyButton(
        AllIcons.Actions.EditSource,
        "跳转源码 (Enter / F4)",
        "跳转源码"
    ).apply { isEnabled = false }
    private val detailCopyPathBtn = createIconOnlyButton(
        AllIcons.Actions.Copy,
        "复制接口路径",
        "复制接口路径"
    ).apply { isEnabled = false }
    private val detailDiffBtn = createIconOnlyButton(
        AllIcons.Actions.Diff,
        "左右对比差异 (Ctrl+D)",
        "左右对比差异"
    ).apply { isEnabled = false }
    private val detailPreviewOneBtn = createIconOnlyButton(
        AllIcons.Actions.Preview,
        "预览 OpenAPI 补丁",
        "预览补丁"
    ).apply { isEnabled = false }
    private val detailMoreBtn = createIconOnlyButton(
        AllIcons.Actions.More,
        "更多操作（生成 .http / 复制完整接口 / 忽略）",
        "更多操作"
    ).apply { isEnabled = false }
    private val detailSyncOneBtn = createCompactButton("同步", AllIcons.Actions.Upload).apply {
        isEnabled = false
    }

    private val detailTableModel = object : DefaultTableModel(
        arrayOf("级别", "变更类型", "字段 / 位置", "文档值 → 代码值 / 说明"),
        0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }
    private val detailTable = JBTable(detailTableModel).apply {
        setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
        rowHeight = JBUI.scale(26)
        setShowGrid(false)
        intercellSpacing = JBUI.size(0, 1)
        tableHeader.reorderingAllowed = false
        columnModel.getColumn(0).apply {
            preferredWidth = JBUI.scale(78)
            maxWidth = JBUI.scale(96)
            cellRenderer = SeverityCellRenderer()
        }
        columnModel.getColumn(1).apply {
            preferredWidth = JBUI.scale(100)
            maxWidth = JBUI.scale(130)
        }
        columnModel.getColumn(2).apply {
            preferredWidth = JBUI.scale(170)
            cellRenderer = TooltipTextCellRenderer()
        }
        columnModel.getColumn(3).apply {
            preferredWidth = JBUI.scale(280)
            cellRenderer = TooltipTextCellRenderer()
        }
    }

    private val splitter = OnePixelSplitter(false, "DocSync.DriftBoard.Splitter", 0.48f)

    init {
        refreshModuleScopeOptions()
        updateScanModeButton()
        updateTargetStatusBadge()
        updateEmptyStates()

        DocSyncSettings.getInstance(project).preloadTokensAsync {
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    updateTargetStatusBadge()
                    updateSelectionButtons()
                    renderSelectedDetail()
                    updateEmptyStates()
                }
            }
        }

        wireActions()
        wireTableInteractions()
        wireKeyboardShortcuts()
        buildLayout()
        wireResponsiveSplitter()
    }

    private fun invalidateReportForChange(reason: String) {
        scanGeneration.incrementAndGet()
        activeScanScopeName = null
        boundContext = null
        currentReport = null
        allRows.clear()
        visibleRows.clear()
        lastScanError = null
        reportIncompleteReason = null
        reportCanceled = false
        reportStaleReason = reason
        isScanning = false
        endpointTable.setPaintBusy(false)
        scanRunBtn.isEnabled = true
        scanModeDropBtn.isEnabled = true
        endpointTableModel.fireTableDataChanged()
        updateFilterCounts()
        clearDetail()
        updateSelectionButtons()
        retryLink.isVisible = true
        openLogLink.isVisible = false
        summaryLabel.text = reason
        updateEmptyStates()
    }

    /**
     * Fast EDT check before any action on current rows (preview, sync, diff).
     * Catches config changes made outside the ToolWindow (e.g. IDE global Settings or Gutter).
     */
    private fun ensureBoundReportValidOnEdt(): BoundReportContext? {
        val ctx = boundContext ?: return null
        val liveFp = DocSyncUiHelpers.computeStateFingerprint(DocSyncSettings.getInstance(project).state)
        if (liveFp != ctx.stateFingerprint) {
            invalidateReportForChange("检测到文档源或模块映射配置已变更，请重新扫描后再操作")
            updateTargetStatusBadge()
            return null
        }
        return ctx
    }

    private fun configureEndpointColumns(table: JBTable) {
        table.columnModel.getColumn(0).apply {
            preferredWidth = JBUI.scale(30)
            maxWidth = JBUI.scale(36)
            minWidth = JBUI.scale(28)
        }
        table.columnModel.getColumn(1).apply {
            preferredWidth = JBUI.scale(76)
            maxWidth = JBUI.scale(92)
            cellRenderer = SeverityCellRenderer()
        }
        table.columnModel.getColumn(2).apply {
            preferredWidth = JBUI.scale(62)
            maxWidth = JBUI.scale(76)
            cellRenderer = MethodCellRenderer()
        }
        table.columnModel.getColumn(3).apply {
            preferredWidth = JBUI.scale(300)
            cellRenderer = EndpointPathCellRenderer()
        }
        table.columnModel.getColumn(4).apply {
            preferredWidth = JBUI.scale(64)
            maxWidth = JBUI.scale(80)
            cellRenderer = CountCellRenderer()
        }
    }

    private fun createCompactButton(text: String, icon: Icon): JButton {
        return JButton(text, icon).apply {
            isFocusPainted = false
            margin = JBUI.insets(2, 8)
            font = JBFont.label()
        }
    }

    private fun createIconOnlyButton(icon: Icon, tooltip: String, accessibleName: String): JButton {
        return JButton(icon).apply {
            isFocusPainted = false
            toolTipText = tooltip
            this.accessibleContext.accessibleName = accessibleName
            margin = JBUI.insets(2, 5)
            preferredSize = JBUI.size(28, 26)
        }
    }

    private fun createFilterChip(text: String, filter: SeverityFilter): JToggleButton {
        return JToggleButton(text).apply {
            isFocusPainted = false
            font = JBFont.small()
            margin = JBUI.insets(1, 6)
            isSelected = (filter == SeverityFilter.ALL)
            addActionListener {
                activeSeverityFilter = filter
                syncFilterChipStates()
                applyFilters()
            }
        }
    }

    private fun syncFilterChipStates() {
        filterAllBtn.isSelected = activeSeverityFilter == SeverityFilter.ALL
        filterBreakingBtn.isSelected = activeSeverityFilter == SeverityFilter.BREAKING
        filterWarningBtn.isSelected = activeSeverityFilter == SeverityFilter.WARNING
        filterZombieBtn.isSelected = activeSeverityFilter == SeverityFilter.ZOMBIE
    }

    private fun wireActions() {
        scanRunBtn.addActionListener { runScanWithCurrentMode() }
        scanModeDropBtn.addActionListener { showScanModeMenu() }
        moduleScopeBox.addActionListener {
            if (suppressScopeEvent) return@addActionListener
            val newScope = moduleScopeBox.selectedItem as? String
            val boundScope = boundContext?.scopeName ?: activeScanScopeName
            if (boundScope != null && newScope != boundScope) {
                invalidateReportForChange("扫描范围已切换为「${newScope ?: "默认"}」，请重新扫描后再操作")
            }
            updateTargetStatusBadge()
        }
        targetBadgeBtn.addActionListener { openSettingsAndRefresh() }
        settingsBtn.addActionListener { openSettingsAndRefresh() }
        topOverflowBtn.addActionListener { showTopOverflowMenu() }

        toggleSplitBtn.addActionListener {
            val nextVertical = !splitter.orientation
            userOrientationOverride = nextVertical
            applySplitterOrientation(nextVertical)
        }

        toggleSelectAllBtn.addActionListener { toggleSelectAllVisible() }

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
        detailPathComponent.addMouseListener(object : MouseAdapter() {
            override fun mouseClicked(e: MouseEvent) {
                val row = selectedVisibleRow() ?: return
                copyPathToClipboard(row.drift.path)
            }
        })
        detailSyncOneBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            syncSingleRowWithConfirm(row)
        }
        detailPreviewOneBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            previewSingleRow(row)
        }
        detailDiffBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            if (ensureBoundReportValidOnEdt() == null) return@addActionListener
            EndpointDiffViewer.show(project, row.drift, row.target)
        }
        detailMoreBtn.addActionListener {
            val row = selectedVisibleRow() ?: return@addActionListener
            showDetailMoreMenu(row)
        }

        moduleFilterBox.addActionListener {
            if (!suppressModuleFilterEvent) applyFilters()
        }
        searchField.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = applyFilters()
            override fun removeUpdate(e: DocumentEvent?) = applyFilters()
            override fun changedUpdate(e: DocumentEvent?) = applyFilters()
        })

        endpointTable.selectionModel.addListSelectionListener { e ->
            if (!e.valueIsAdjusting) {
                renderSelectedDetail()
            }
        }
    }

    private fun toggleSelectAllVisible() {
        val selectable = visibleRows.filter { !it.drift.isZombie }
        val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
        selectable.forEach { it.selected = !allSelected }
        endpointTableModel.fireTableDataChanged()
        updateSelectionButtons()
    }

    private fun showTopOverflowMenu() {
        val selectable = visibleRows.filter { !it.drift.isZombie }
        val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
        val currentScope = moduleScopeBox.selectedItem as? String ?: "默认（全项目）"

        val scopeMenu = JMenu("扫描范围：$currentScope").apply {
            icon = AllIcons.Nodes.ModuleGroup
            val group = ButtonGroup()
            for (i in 0 until moduleScopeBox.itemCount) {
                val itemLabel = moduleScopeBox.getItemAt(i) ?: continue
                val radio = JRadioButtonMenuItem(itemLabel, i == moduleScopeBox.selectedIndex).apply {
                    addActionListener {
                        if (moduleScopeBox.selectedIndex != i) {
                            moduleScopeBox.selectedIndex = i
                        }
                    }
                }
                group.add(radio)
                add(radio)
            }
        }

        val currentResultMod = selectedResultModuleDisplayLabel()
        val hasMultiResultModules = moduleFilterBox.itemCount > 2 || moduleFilterBox.selectedIndex > 0
        val resultModuleMenu = if (hasMultiResultModules) {
            JMenu("结果筛选（模块）：$currentResultMod").apply {
                icon = AllIcons.General.Filter
                val group = ButtonGroup()
                for (i in 0 until moduleFilterBox.itemCount) {
                    val itemLabel = moduleFilterBox.getItemAt(i) ?: continue
                    val radio = JRadioButtonMenuItem(itemLabel, i == moduleFilterBox.selectedIndex).apply {
                        addActionListener {
                            if (moduleFilterBox.selectedIndex != i) {
                                moduleFilterBox.selectedIndex = i
                            }
                        }
                    }
                    group.add(radio)
                    add(radio)
                }
            }
        } else {
            null
        }

        val menu = JPopupMenu().apply {
            add(scopeMenu)
            if (resultModuleMenu != null || hasActiveFilters()) {
                addSeparator()
                if (resultModuleMenu != null) {
                    add(resultModuleMenu)
                }
                add(JMenuItem("清除结果筛选", AllIcons.Actions.Cancel).apply {
                    isEnabled = hasActiveFilters()
                    addActionListener { resetFilters() }
                })
            }
            addSeparator()
            add(JMenuItem("预览已勾选补丁", AllIcons.Actions.Preview).apply {
                isEnabled = previewSelectedBtn.isEnabled
                addActionListener { previewSelectedEndpoints() }
            })
            add(JMenuItem(if (allSelected) "取消全选当前列表" else "全选当前列表", AllIcons.Actions.Selectall).apply {
                isEnabled = selectable.isNotEmpty()
                addActionListener { toggleSelectAllVisible() }
            })
            add(JMenuItem(if (splitter.orientation) "切换为左右分栏" else "切换为上下分栏", toggleSplitBtn.icon).apply {
                addActionListener {
                    val nextVertical = !splitter.orientation
                    userOrientationOverride = nextVertical
                    applySplitterOrientation(nextVertical)
                }
            })
            addSeparator()
            add(JMenuItem("打开 DocSync 设置", AllIcons.General.Settings).apply {
                addActionListener { openSettingsAndRefresh() }
            })
        }
        menu.show(topOverflowBtn, 0, topOverflowBtn.height)
    }

    private fun showScanModeMenu() {
        val baseRef = DocSyncSettings.getInstance(project).state.gitDiffBase.trim().ifBlank { "origin/main" }
        val step = object : BaseListPopupStep<ScanMode>("选择扫描方式", ScanMode.entries.toList()) {
            override fun getTextFor(value: ScanMode): String = when (value) {
                ScanMode.FULL -> "全量扫描（全部源码）"
                ScanMode.INCREMENTAL -> "增量扫描 (git diff $baseRef)"
            }

            override fun getIconFor(value: ScanMode): Icon = value.icon

            override fun onChosen(selectedValue: ScanMode, finalChoice: Boolean): PopupStep<*>? {
                return doFinalStep {
                    lastScanMode = selectedValue
                    updateScanModeButton()
                    runScanWithCurrentMode()
                }
            }
        }
        JBPopupFactory.getInstance()
            .createListPopup(step)
            .show(RelativePoint(scanRunBtn, Point(0, scanRunBtn.height)))
    }

    private fun updateScanModeButton() {
        val baseRef = DocSyncSettings.getInstance(project).state.gitDiffBase.trim().ifBlank { "origin/main" }
        scanRunBtn.icon = lastScanMode.icon
        scanRunBtn.text = when (lastScanMode) {
            ScanMode.FULL -> "全量扫描"
            ScanMode.INCREMENTAL -> "增量 ($baseRef)"
        }
        scanRunBtn.toolTipText = when (lastScanMode) {
            ScanMode.FULL -> "当前扫描方式：全量扫描（点击立即执行，点击右侧下拉箭头可切换增量扫描）"
            ScanMode.INCREMENTAL -> "当前扫描方式：增量扫描（对比 $baseRef，点击立即执行，点击右侧下拉箭头可切换全量扫描）"
        }
    }

    private fun runScanWithCurrentMode() {
        when (lastScanMode) {
            ScanMode.FULL -> runScan(gitDiffBase = null)
            ScanMode.INCREMENTAL -> {
                val baseRef = DocSyncSettings.getInstance(project).state.gitDiffBase.trim().ifBlank { "origin/main" }
                runScan(gitDiffBase = baseRef)
            }
        }
    }

    private fun openSettingsAndRefresh() {
        val beforeFingerprint = DocSyncUiHelpers.computeStateFingerprint(DocSyncSettings.getInstance(project).state)
        ShowSettingsUtil.getInstance().showSettingsDialog(project, "DocSync")
        refreshModuleScopeOptions()
        updateScanModeButton()
        val afterFingerprint = DocSyncUiHelpers.computeStateFingerprint(DocSyncSettings.getInstance(project).state)
        val boundFp = boundContext?.stateFingerprint
        if ((boundFp != null && afterFingerprint != boundFp) || (isScanning && afterFingerprint != beforeFingerprint)) {
            invalidateReportForChange("文档源或模块映射配置已变更，请重新扫描以匹配新目标")
        }
        DocSyncSettings.getInstance(project).preloadTokensAsync {
            ApplicationManager.getApplication().invokeLater {
                if (!project.isDisposed) {
                    updateTargetStatusBadge()
                    updateSelectionButtons()
                    renderSelectedDetail()
                    updateEmptyStates()
                }
            }
        }
    }

    private fun showDetailMoreMenu(epRow: EndpointRow) {
        val ep = epRow.drift
        val menu = JPopupMenu().apply {
            if (!ep.isZombie) {
                add(JMenuItem("生成 HTTP Client (.http) 调试请求", AllIcons.Actions.Execute).apply {
                    addActionListener {
                        DocSyncHttpScratchOpener.openForEndpoint(
                            project = project,
                            method = ep.method,
                            path = ep.path,
                            target = epRow.target,
                            fileFilter = ep.sourceFile.ifBlank { null }
                        )
                    }
                })
                addSeparator()
            }
            add(JMenuItem("复制完整接口 (${ep.key})", AllIcons.Actions.Copy).apply {
                addActionListener { copyPathToClipboard(ep.key) }
            })
            addSeparator()
            add(JMenuItem("忽略此接口（写入 .docsyncrc.yaml）", AllIcons.Actions.Cancel).apply {
                addActionListener { ignoreEndpoint(ep.key) }
            })
        }
        menu.show(detailMoreBtn, 0, detailMoreBtn.height)
    }

    private fun wireTableInteractions() {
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
                if (!endpointTable.isRowSelected(rowIdx)) {
                    endpointTable.setRowSelectionInterval(rowIdx, rowIdx)
                }
                val epRow = visibleRows[rowIdx]
                val ep = epRow.drift
                val menu = JPopupMenu().apply {
                    if (!ep.isZombie) {
                        add(JMenuItem("跳转到接口声明", AllIcons.Actions.EditSource).apply {
                            addActionListener { DocSyncSourceNavigator.navigateToEndpoint(project, ep) }
                        })
                        add(JMenuItem("左右对比差异", AllIcons.Actions.Diff).apply {
                            addActionListener {
                                if (ensureBoundReportValidOnEdt() != null) {
                                    EndpointDiffViewer.show(project, ep, epRow.target)
                                }
                            }
                        })
                        add(JMenuItem("生成 HTTP Client (.http) 调试请求", AllIcons.Actions.Execute).apply {
                            addActionListener {
                                DocSyncHttpScratchOpener.openForEndpoint(
                                    project = project,
                                    method = ep.method,
                                    path = ep.path,
                                    target = epRow.target,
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
                            addActionListener { previewSingleRow(epRow) }
                        })
                        val settings = DocSyncSettings.getInstance(project)
                        val platformName = settings.activePlatformDisplayName()
                        val canSync = settings.isSyncTargetConfigured() && !reportCanceled && reportStaleReason == null && boundContext != null
                        val disabledReason = when {
                            reportStaleReason != null -> reportStaleReason
                            reportCanceled -> "本次扫描已取消，请重新扫描后再同步"
                            boundContext == null -> "当前报告不可用，请重新扫描"
                            else -> settings.syncDisabledReason()
                        }
                        add(JMenuItem("同步此接口到 $platformName", AllIcons.Actions.Upload).apply {
                            isEnabled = canSync
                            toolTipText = if (canSync) "同步此接口到 $platformName" else disabledReason
                            addActionListener { syncSingleRowWithConfirm(epRow) }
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
    }

    private fun wireKeyboardShortcuts() {
        val shortcutMask = Toolkit.getDefaultToolkit().menuShortcutKeyMaskEx

        val panelInputMap = getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT)
        panelInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_F, shortcutMask), "docsync.focusSearch")
        actionMap.put("docsync.focusSearch", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                searchField.requestFocusInWindow()
                searchField.textEditor.selectAll()
            }
        })

        val epInputMap = endpointTable.getInputMap(JComponent.WHEN_FOCUSED)
        epInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, 0), "docsync.toggleCheck")
        epInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "docsync.jumpEndpoint")
        epInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_F4, 0), "docsync.jumpEndpoint")
        epInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_D, shortcutMask), "docsync.openDiff")

        endpointTable.actionMap.put("docsync.toggleCheck", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                val selectedIndices = endpointTable.selectedRows
                if (selectedIndices.isEmpty()) return
                val targetRows = selectedIndices.toList()
                    .mapNotNull { visibleRows.getOrNull(it) }
                    .filter { !it.drift.isZombie }
                if (targetRows.isEmpty()) return
                val nextSelected = targetRows.any { !it.selected }
                targetRows.forEach { it.selected = nextSelected }
                endpointTableModel.fireTableDataChanged()
                endpointTable.clearSelection()
                for (idx in selectedIndices) {
                    if (idx in visibleRows.indices) {
                        endpointTable.addRowSelectionInterval(idx, idx)
                    }
                }
                updateSelectionButtons()
            }
        })
        endpointTable.actionMap.put("docsync.jumpEndpoint", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                val row = selectedVisibleRow() ?: return
                if (!row.drift.isZombie) {
                    DocSyncSourceNavigator.navigateToEndpoint(project, row.drift)
                }
            }
        })
        endpointTable.actionMap.put("docsync.openDiff", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                val row = selectedVisibleRow() ?: return
                if (ensureBoundReportValidOnEdt() == null) return
                EndpointDiffViewer.show(project, row.drift, row.target)
            }
        })

        val detailInputMap = detailTable.getInputMap(JComponent.WHEN_FOCUSED)
        detailInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "docsync.jumpField")
        detailInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_F4, 0), "docsync.jumpField")
        detailInputMap.put(KeyStroke.getKeyStroke(KeyEvent.VK_D, shortcutMask), "docsync.openDiffFromDetail")

        detailTable.actionMap.put("docsync.jumpField", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                val epRow = selectedVisibleRow() ?: return
                val detailIdx = detailTable.selectedRow
                if (detailIdx in 0 until detailTableModel.rowCount) {
                    val fieldPath = detailTableModel.getValueAt(detailIdx, 2)?.toString().orEmpty()
                    DocSyncSourceNavigator.navigateToField(project, epRow.drift, fieldPath)
                } else if (!epRow.drift.isZombie) {
                    DocSyncSourceNavigator.navigateToEndpoint(project, epRow.drift)
                }
            }
        })
        detailTable.actionMap.put("docsync.openDiffFromDetail", object : AbstractAction() {
            override fun actionPerformed(e: ActionEvent?) {
                val row = selectedVisibleRow() ?: return
                if (ensureBoundReportValidOnEdt() == null) return
                EndpointDiffViewer.show(project, row.drift, row.target)
            }
        })
    }

    private fun buildLayout() {
        val scanGroup = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(scanRunBtn)
            add(scanModeDropBtn)
        }
        val leftActions = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(scanGroup)
            add(Box.createHorizontalStrut(JBUI.scale(6)))
            add(scopePrefixLabel)
            add(moduleScopeBox.apply {
                minimumSize = Dimension(JBUI.scale(84), JBUI.scale(26))
                maximumSize = Dimension(JBUI.scale(175), JBUI.scale(26))
                preferredSize = Dimension(JBUI.scale(136), JBUI.scale(26))
            })
            add(Box.createHorizontalStrut(JBUI.scale(6)))
            add(syncSelectedBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(previewSelectedBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(toggleSplitBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(settingsBtn)
            add(topOverflowBtn)
        }

        val topBar = JPanel(BorderLayout(JBUI.scale(6), 0)).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(3, 8)
            )
            add(leftActions, BorderLayout.WEST)
            targetBadgeBtn.minimumSize = Dimension(JBUI.scale(90), JBUI.scale(24))
            add(targetBadgeBtn, BorderLayout.CENTER)
        }

        val filterBar = JPanel(FilterBarLayout(searchField)).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(3, 8)
            )
            add(searchField)
            add(filterAllBtn)
            add(filterBreakingBtn)
            add(filterWarningBtn)
            add(filterZombieBtn)

            val modNaturalH = moduleFilterBox.preferredSize.height
            moduleFilterBox.setUsePreferredSizeAsMinimum(false)
            moduleFilterBox.minimumSize = Dimension(JBUI.scale(64), modNaturalH)
            moduleFilterBox.preferredSize = Dimension(JBUI.scale(108), modNaturalH)
            moduleFilterBox.maximumSize = Dimension(JBUI.scale(130), modNaturalH)
            add(moduleFilterBox)

            add(toggleSelectAllBtn)
            add(clearFilterLink)
        }
        filterBarPanel = filterBar

        val headerPanel = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(topBar)
            add(filterBar)
        }

        val detailRightBtns = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(detailJumpBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(detailCopyPathBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(detailDiffBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(detailPreviewOneBtn)
            add(Box.createHorizontalStrut(JBUI.scale(2)))
            add(detailMoreBtn)
            add(Box.createHorizontalStrut(JBUI.scale(4)))
            add(detailSyncOneBtn)
        }
        val detailHeader = DetailHeaderPanel(
            methodBadge = detailMethodBadge,
            pathComponent = detailPathComponent,
            metaLabel = detailMetaLabel,
            rightButtons = detailRightBtns,
            onPathAvailableWidthChanged = { availW ->
                renderDetailPathForAvailableWidth(availW)
            }
        ).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineBottom(JBColor.border()),
                JBUI.Borders.empty(4, 8)
            )
        }
        detailHeaderPanel = detailHeader
        val detailPanel = JPanel(BorderLayout()).apply {
            add(detailHeader, BorderLayout.NORTH)
            add(JBScrollPane(detailTable).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
        }

        splitter.firstComponent = JBScrollPane(endpointTable).apply { border = JBUI.Borders.empty() }
        splitter.secondComponent = detailPanel

        val statusLeft = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.X_AXIS)
            isOpaque = false
            add(summaryLabel)
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(hiddenSelectedLabel)
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(retryLink)
            add(Box.createHorizontalStrut(JBUI.scale(8)))
            add(openLogLink)
        }
        val statusBar = JPanel(BorderLayout(JBUI.scale(8), 0)).apply {
            border = BorderFactory.createCompoundBorder(
                JBUI.Borders.customLineTop(JBColor.border()),
                JBUI.Borders.empty(2, 8)
            )
            add(statusLeft, BorderLayout.CENTER)
            add(keyboardHintLabel, BorderLayout.EAST)
        }

        add(headerPanel, BorderLayout.NORTH)
        add(splitter, BorderLayout.CENTER)
        add(statusBar, BorderLayout.SOUTH)
    }

    private fun wireResponsiveSplitter() {
        addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent?) {
                applyResponsiveVisibility(width)
            }
        })
    }

    private fun selectedResultModuleName(): String? {
        if (moduleFilterBox.selectedIndex <= 0) return null
        return (moduleFilterBox.selectedItem as? String)?.substringBeforeLast(" (")?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun selectedResultModuleDisplayLabel(): String {
        return (moduleFilterBox.selectedItem as? String)?.takeIf { it.isNotBlank() } ?: "全部模块"
    }

    private fun updateOverflowFilterFeedback(ultraNarrow: Boolean) {
        val activeFilters = hasActiveFilters()
        val selectedMod = selectedResultModuleName()
        if (ultraNarrow && activeFilters) {
            val details = mutableListOf<String>()
            if (selectedMod != null) details.add("结果模块：$selectedMod")
            if (activeSeverityFilter != SeverityFilter.ALL) details.add("级别筛选已启用")
            if (searchField.text.isNotBlank()) details.add("搜索词已启用")
            val detailSummary = details.joinToString("，")
            topOverflowBtn.icon = AllIcons.General.Filter
            topOverflowBtn.toolTipText = "更多操作（$detailSummary；点击切换结果模块或清除筛选）"
            topOverflowBtn.accessibleContext.accessibleName = "更多操作（已启用结果筛选：$detailSummary）"
        } else {
            topOverflowBtn.icon = AllIcons.Actions.More
            topOverflowBtn.toolTipText = "更多操作（扫描范围 / 结果筛选 / 预览 / 分栏 / 全选 / 设置）"
            topOverflowBtn.accessibleContext.accessibleName = "更多操作"
        }
    }

    private fun updateResponsiveFilterChips(w: Int = width) {
        val ultraNarrow = w > 0 && w < JBUI.scale(560)
        val hasZombies = allRows.any { it.drift.isZombie }
        filterZombieBtn.isVisible = !ultraNarrow || activeSeverityFilter == SeverityFilter.ZOMBIE || hasZombies
        val hasMultiModules = moduleFilterBox.itemCount > 2
        moduleFilterBox.isVisible = hasMultiModules && !ultraNarrow
        clearFilterLink.isVisible = hasActiveFilters() && !ultraNarrow
        updateOverflowFilterFeedback(ultraNarrow)
        updateSummary()
        filterBarPanel?.revalidate()
        filterBarPanel?.repaint()
    }

    private fun applyResponsiveVisibility(w: Int) {
        if (w <= 0) return
        val ultraNarrow = w < JBUI.scale(560)
        val compact = w < JBUI.scale(760)
        keyboardHintLabel.isVisible = w >= JBUI.scale(860)

        scopePrefixLabel.isVisible = !compact
        previewSelectedBtn.isVisible = !compact
        toggleSplitBtn.isVisible = !compact
        settingsBtn.isVisible = !compact
        topOverflowBtn.isVisible = compact
        toggleSelectAllBtn.isVisible = !compact
        moduleScopeBox.isVisible = !ultraNarrow
        updateResponsiveFilterChips(w)

        if (userOrientationOverride == null) {
            val shouldVertical = w < JBUI.scale(620)
            if (splitter.orientation != shouldVertical) {
                applySplitterOrientation(shouldVertical)
            }
        }
        revalidate()
    }

    private fun applySplitterOrientation(vertical: Boolean) {
        splitter.orientation = vertical
        toggleSplitBtn.icon = if (vertical) AllIcons.Actions.SplitHorizontally else AllIcons.Actions.SplitVertically
        toggleSplitBtn.toolTipText = if (vertical) "切换为左右分栏" else "切换为上下分栏"
    }

    private fun updateTargetStatusBadge() {
        val settings = DocSyncSettings.getInstance(project)
        val selectedScope = moduleScopeBox.selectedItem as? String
        val groupedMode = selectedScope == GROUPED_SCOPE_LABEL
        val groupedCount = if (groupedMode) {
            settings.state.moduleMappings.count { it.moduleOrPath.isNotBlank() }
        } else {
            0
        }
        val activeTarget = resolveSelectedScopeTarget()
        val info = DocSyncUiHelpers.describeTargetStatus(
            state = settings.state,
            projectBasePath = project.basePath,
            isDocConfigured = settings.isDocSourceConfigured(),
            isSyncConfigured = settings.isSyncTargetConfigured(),
            syncDisabledReason = settings.syncDisabledReason(),
            activeTarget = activeTarget,
            groupedMode = groupedMode,
            groupedCount = groupedCount
        )
        targetBadgeBtn.text = info.badgeText
        targetBadgeBtn.toolTipText = info.tooltipText
        when (info.level) {
            TargetStatusLevel.READY -> {
                targetBadgeBtn.icon = AllIcons.General.InspectionsOK
                targetBadgeBtn.foreground = JBColor(Color(0x1B5E20), Color(0x81C784))
            }
            TargetStatusLevel.READ_ONLY -> {
                targetBadgeBtn.icon = AllIcons.Nodes.Padlock
                targetBadgeBtn.foreground = JBColor(Color(0x6D4C00), Color(0xFFD54F))
            }
            TargetStatusLevel.WARNING, TargetStatusLevel.UNCONFIGURED -> {
                targetBadgeBtn.icon = AllIcons.General.Warning
                targetBadgeBtn.foreground = JBColor(Color(0xB26A00), Color(0xFFC66D))
            }
        }
    }

    private fun hasActiveFilters(): Boolean {
        return activeSeverityFilter != SeverityFilter.ALL ||
            moduleFilterBox.selectedIndex > 0 ||
            searchField.text.isNotBlank()
    }

    private fun resetFilters() {
        activeSeverityFilter = SeverityFilter.ALL
        syncFilterChipStates()
        suppressModuleFilterEvent = true
        try {
            if (moduleFilterBox.itemCount > 0) moduleFilterBox.selectedIndex = 0
        } finally {
            suppressModuleFilterEvent = false
        }
        searchField.text = ""
        applyFilters()
    }

    private fun updateFilterCounts() {
        val total = allRows.size
        val breaking = allRows.count { it.drift.severity.equals("BREAKING", ignoreCase = true) }
        val warning = allRows.count { it.drift.severity.equals("WARNING", ignoreCase = true) }
        val zombie = allRows.count { it.drift.isZombie }

        filterAllBtn.text = "全部 $total"
        filterBreakingBtn.text = "破坏性 $breaking"
        filterWarningBtn.text = "警告 $warning"
        filterZombieBtn.text = "僵尸 $zombie"

        filterBreakingBtn.isEnabled = breaking > 0 || activeSeverityFilter == SeverityFilter.BREAKING
        filterWarningBtn.isEnabled = warning > 0 || activeSeverityFilter == SeverityFilter.WARNING
        filterZombieBtn.isEnabled = zombie > 0 || activeSeverityFilter == SeverityFilter.ZOMBIE
        updateResponsiveFilterChips()
    }

    private fun updateEmptyStates() {
        val emptyText = endpointTable.emptyText
        emptyText.clear()
        val settings = DocSyncSettings.getInstance(project)
        val configured = settings.isDocSourceConfigured()

        when {
            isScanning -> {
                emptyText.text = "正在扫描接口契约漂移…"
            }
            reportStaleReason != null -> {
                emptyText.text = reportStaleReason!!
                emptyText.appendSecondaryText("立即重新扫描", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    runScanWithCurrentMode()
                }
            }
            lastScanError != null -> {
                emptyText.text = "扫描失败：$lastScanError"
                emptyText.appendSecondaryText("重试扫描", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    runScanWithCurrentMode()
                }
                emptyText.appendSecondaryText("  ·  ", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
                emptyText.appendSecondaryText("查看日志", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    DocSyncToolWindowFactory.selectLogTab(project)
                }
            }
            reportCanceled && allRows.isEmpty() -> {
                emptyText.text = "扫描已取消（结果不完整）"
                emptyText.appendSecondaryText("重新扫描", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    runScanWithCurrentMode()
                }
            }
            currentReport == null && !configured -> {
                emptyText.text = "尚未配置文档源"
                emptyText.appendSecondaryText("打开设置配置 Apifox / Postman / YApi / ApiPost / OpenAPI", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    openSettingsAndRefresh()
                }
            }
            currentReport == null -> {
                emptyText.text = "尚未执行接口契约扫描"
                emptyText.appendSecondaryText("全量扫描", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    lastScanMode = ScanMode.FULL
                    updateScanModeButton()
                    runScan(gitDiffBase = null)
                }
                emptyText.appendSecondaryText("  ·  ", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
                emptyText.appendSecondaryText("增量扫描 (git diff)", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    lastScanMode = ScanMode.INCREMENTAL
                    updateScanModeButton()
                    runScanWithCurrentMode()
                }
            }
            allRows.isEmpty() && reportIncompleteReason != null -> {
                emptyText.text = reportIncompleteReason!!
                emptyText.appendSecondaryText("重试扫描", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    runScanWithCurrentMode()
                }
                emptyText.appendSecondaryText("  ·  ", SimpleTextAttributes.GRAYED_ATTRIBUTES, null)
                emptyText.appendSecondaryText("查看日志", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    DocSyncToolWindowFactory.selectLogTab(project)
                }
            }
            allRows.isEmpty() -> {
                val checked = currentReport?.checkedEndpoints ?: 0
                emptyText.text = "✓ 已检测 $checked 个接口，代码与文档契约完全一致"
                emptyText.appendSecondaryText("重新扫描", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    runScanWithCurrentMode()
                }
            }
            visibleRows.isEmpty() && hasActiveFilters() -> {
                emptyText.text = "当前筛选条件下无匹配接口"
                emptyText.appendSecondaryText("清除筛选条件", SimpleTextAttributes.LINK_PLAIN_ATTRIBUTES) {
                    resetFilters()
                }
            }
        }

        val detailEmpty = detailTable.emptyText
        detailEmpty.clear()
        val selected = selectedVisibleRow()
        if (selected == null) {
            detailEmpty.text = "选择左侧任意接口查看字段级漂移明细"
        } else if (selected.drift.items.isEmpty()) {
            detailEmpty.text = if (selected.drift.isZombie) {
                "文档残留僵尸接口（代码中已移除）"
            } else {
                "此接口为端点级漂移，无字段级差异项"
            }
        }
    }

    private fun refreshModuleScopeOptions() {
        suppressScopeEvent = true
        try {
            val prev = moduleScopeBox.selectedItem as? String
            moduleScopeBox.removeAllItems()
            moduleRootMap.clear()
            moduleScopeBox.addItem("默认（全项目）")

            val added = LinkedHashSet<String>()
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
        } finally {
            suppressScopeEvent = false
        }
    }

    private fun resolveTargetForName(selectedName: String, state: DocSyncSettings.State = DocSyncSettings.getInstance(project).state): ResolvedTarget {
        val resolved = DocSyncSettings.resolveTarget(state, selectedName, selectedName)
        val mappedHasSrc = state.moduleMappings.any {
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

    private fun resolveSelectedScopeTarget(state: DocSyncSettings.State = DocSyncSettings.getInstance(project).state): ResolvedTarget? {
        if (moduleScopeBox.selectedIndex <= 0) return null
        val selectedName = moduleScopeBox.selectedItem as? String ?: return null
        if (selectedName == GROUPED_SCOPE_LABEL) return null
        return resolveTargetForName(selectedName, state)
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

    private fun setScanningState(scanning: Boolean, message: String? = null, clearPreviousReport: Boolean = false) {
        isScanning = scanning
        endpointTable.setPaintBusy(scanning)
        scanRunBtn.isEnabled = !scanning
        scanModeDropBtn.isEnabled = !scanning
        if (scanning) {
            lastScanError = null
            reportIncompleteReason = null
            reportCanceled = false
            reportStaleReason = null
            retryLink.isVisible = false
            openLogLink.isVisible = false
            if (clearPreviousReport) {
                currentReport = null
                boundContext = null
                allRows.clear()
                visibleRows.clear()
                endpointTableModel.fireTableDataChanged()
                updateFilterCounts()
                clearDetail()
                updateSelectionButtons()
            }
            if (!message.isNullOrBlank()) {
                summaryLabel.text = message
            }
        }
        updateEmptyStates()
    }

    private fun runScan(gitDiffBase: String?) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val selectedScope = moduleScopeBox.selectedItem as? String
        if (selectedScope == GROUPED_SCOPE_LABEL) {
            runGroupedModuleScan(gitDiffBase)
            return
        }
        val myGen = scanGeneration.incrementAndGet()
        activeScanScopeName = selectedScope
        val stateSnapshot = DocSyncSettings.getInstance(project).state.deepCopy()
        val target = resolveSelectedScopeTarget(stateSnapshot)
        val scopeTag = target?.matchedRule?.let { " [$it]" }.orEmpty()
        val title = if (gitDiffBase == null) {
            "DocSync: 正在全量扫描接口漂移$scopeTag..."
        } else {
            "DocSync: 正在增量扫描 ($gitDiffBase)$scopeTag..."
        }

        setScanningState(true, title, clearPreviousReport = true)

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val configSnapshot = ConfigSyncGuard.captureOffEdt(stateSnapshot, project.basePath)
                val res = DocSyncCliRunner.runCheckJson(
                    project = project,
                    gitDiffBase = gitDiffBase,
                    target = target,
                    indicator = indicator,
                    stateOverride = configSnapshot.stateSnapshot
                )
                val canceled = indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED
                val parsed = if (canceled) null else DriftReportParser.parse(res.stdout)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed || scanGeneration.get() != myGen) return@invokeLater
                    activeScanScopeName = null
                    setScanningState(false)
                    if (canceled) {
                        reportCanceled = true
                        currentReport = null
                        boundContext = null
                        allRows.clear()
                        visibleRows.clear()
                        endpointTableModel.fireTableDataChanged()
                        updateFilterCounts()
                        clearDetail()
                        updateSelectionButtons()
                        retryLink.isVisible = true
                        openLogLink.isVisible = false
                        summaryLabel.text = "扫描已取消（可点击「重新扫描」）"
                        updateEmptyStates()
                        return@invokeLater
                    }
                    if (DocSyncCliRunner.isNotFoundError(res) || DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                        lastScanError = "DocSync CLI 未就绪或版本过旧"
                        retryLink.isVisible = true
                        openLogLink.isVisible = true
                        summaryLabel.text = "扫描失败：DocSync CLI 未就绪"
                        updateEmptyStates()
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync CLI 异常", res)
                        return@invokeLater
                    }
                    if (parsed == null) {
                        val err = res.stderr.ifBlank { res.stdout }.ifBlank { "扫描失败（退出码 ${res.exitCode}）" }
                        val oneLine = err.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty().take(90)
                        lastScanError = oneLine.ifBlank { "退出码 ${res.exitCode}" }
                        retryLink.isVisible = true
                        openLogLink.isVisible = true
                        summaryLabel.text = "扫描失败：$lastScanError"
                        updateEmptyStates()
                        DocSyncToolWindowFactory.appendOutput(project, "[SCAN FAILED]\n$err", highlightLogTab = true)
                        return@invokeLater
                    }
                    lastScanError = null
                    reportIncompleteReason = null
                    reportCanceled = false
                    reportStaleReason = null
                    boundContext = if (configSnapshot.isVerified) {
                        BoundReportContext(
                            generation = myGen,
                            scopeName = selectedScope,
                            snapshot = configSnapshot
                        )
                    } else {
                        null
                    }
                    if (!configSnapshot.isVerified) {
                        reportStaleReason = "项目配置文件不可读，仅展示扫描结果并禁止直接写入"
                    }
                    retryLink.isVisible = false
                    openLogLink.isVisible = false
                    loadReport(parsed, scopeTag, target)
                }
            }
        })
    }

    private fun runGroupedModuleScan(gitDiffBase: String?) {
        val stateSnapshot = DocSyncSettings.getInstance(project).state.deepCopy()
        val mappings = stateSnapshot.moduleMappings
            .map { it.moduleOrPath.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (mappings.isEmpty()) {
            DocSyncPlatformSupport.notifyInfo(project, "未配置多模块映射", "请先在 设置 → 工具 → DocSync 中配置多模块映射。")
            return
        }
        val myGen = scanGeneration.incrementAndGet()
        activeScanScopeName = GROUPED_SCOPE_LABEL
        val title = if (gitDiffBase == null) {
            "DocSync: 正在按多模块映射分组全量扫描 (${mappings.size} 个模块)..."
        } else {
            "DocSync: 正在按多模块映射分组增量扫描 ($gitDiffBase)..."
        }

        setScanningState(true, title, clearPreviousReport = true)

        ProgressManager.getInstance().run(object : Task.Backgroundable(project, title, true) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = false
                val configSnapshot = ConfigSyncGuard.captureOffEdt(stateSnapshot, project.basePath)
                val mergedRows = mutableListOf<EndpointRow>()
                val moduleCounts = LinkedHashMap<String, Int>()
                var totalChecked = 0
                var totalBreaking = 0
                var totalWarning = 0
                var totalZombie = 0
                var succeededModules = 0
                var canceled = false
                val errors = mutableListOf<String>()

                for ((idx, modName) in mappings.withIndex()) {
                    if (indicator.isCanceled) {
                        canceled = true
                        break
                    }
                    indicator.text = "正在扫描模块 (${idx + 1}/${mappings.size}): $modName..."
                    indicator.fraction = idx.toDouble() / mappings.size.toDouble()
                    val modTarget = resolveTargetForName(modName, stateSnapshot)
                    val res = DocSyncCliRunner.runCheckJson(
                        project = project,
                        gitDiffBase = gitDiffBase,
                        target = modTarget,
                        indicator = indicator,
                        stateOverride = stateSnapshot
                    )
                    if (indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                        canceled = true
                        break
                    }
                    if (DocSyncCliRunner.isNotFoundError(res) || DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                        ApplicationManager.getApplication().invokeLater {
                            if (project.isDisposed || scanGeneration.get() != myGen) return@invokeLater
                            activeScanScopeName = null
                            setScanningState(false)
                            lastScanError = "DocSync CLI 未就绪或版本过旧"
                            retryLink.isVisible = true
                            openLogLink.isVisible = true
                            updateEmptyStates()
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
                    succeededModules++
                    totalChecked += parsed.checkedEndpoints
                    totalBreaking += parsed.breakingCount
                    totalWarning += parsed.warningCount
                    totalZombie += parsed.zombieCount
                    for (ep in parsed.endpoints) {
                        mergedRows.add(
                            EndpointRow(
                                rowId = rowIdGenerator.getAndIncrement(),
                                drift = ep,
                                selected = !ep.isZombie && !canceled,
                                moduleName = modName,
                                target = modTarget
                            )
                        )
                        moduleCounts[modName] = (moduleCounts[modName] ?: 0) + 1
                    }
                }
                indicator.fraction = 1.0

                val outcome = DocSyncUiHelpers.evaluateGroupedScanOutcome(
                    succeededModules = succeededModules,
                    failedModules = errors.size,
                    canceled = canceled
                )

                val mergedReport = DriftReport(
                    checkedEndpoints = totalChecked,
                    driftedEndpoints = mergedRows.size,
                    breakingCount = totalBreaking,
                    warningCount = totalWarning,
                    zombieCount = totalZombie,
                    endpoints = mergedRows.map { it.drift }
                )

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed || scanGeneration.get() != myGen) return@invokeLater
                    activeScanScopeName = null
                    setScanningState(false)
                    reportStaleReason = null

                    when (outcome) {
                        GroupedScanOutcome.ALL_FAILED -> {
                            currentReport = null
                            boundContext = null
                            allRows.clear()
                            visibleRows.clear()
                            lastScanError = "全部 ${errors.size} 个模块扫描失败，请查看日志输出"
                            reportIncompleteReason = null
                            reportCanceled = false
                            endpointTableModel.fireTableDataChanged()
                            updateFilterCounts()
                            clearDetail()
                            updateSelectionButtons()
                            retryLink.isVisible = true
                            openLogLink.isVisible = true
                            summaryLabel.text = "分组扫描失败：全部 ${errors.size} 个模块异常"
                            updateEmptyStates()
                            DocSyncToolWindowFactory.appendOutput(
                                project,
                                "[GROUPED SCAN ALL FAILED]\n" + errors.joinToString("\n"),
                                highlightLogTab = true
                            )
                        }
                        GroupedScanOutcome.CANCELED -> {
                            currentReport = mergedReport
                            boundContext = null
                            allRows.clear()
                            mergedRows.forEach { it.selected = false }
                            allRows.addAll(mergedRows)
                            lastScanError = null
                            reportCanceled = true
                            reportIncompleteReason = "分组扫描已取消（仅完成 $succeededModules/${mappings.size} 个模块，结果不完整，已禁止直接同步）"
                            rebuildModuleFilterOptions(moduleCounts)
                            updateFilterCounts()
                            applyFilters()
                            lastScopeTag = " [按映射分组 · 已取消]"
                            retryLink.isVisible = true
                            openLogLink.isVisible = errors.isNotEmpty()
                            summaryLabel.text = reportIncompleteReason!!
                            if (visibleRows.isNotEmpty()) {
                                endpointTable.setRowSelectionInterval(0, 0)
                                renderSelectedDetail()
                            } else {
                                clearDetail()
                            }
                            if (errors.isNotEmpty()) {
                                DocSyncToolWindowFactory.appendOutput(
                                    project,
                                    "[GROUPED SCAN CANCELED WITH ERRORS]\n" + errors.joinToString("\n"),
                                    highlightLogTab = true
                                )
                            }
                        }
                        GroupedScanOutcome.PARTIAL_FAILURE -> {
                            currentReport = mergedReport
                            boundContext = if (configSnapshot.isVerified) {
                                BoundReportContext(
                                    generation = myGen,
                                    scopeName = GROUPED_SCOPE_LABEL,
                                    snapshot = configSnapshot
                                )
                            } else {
                                null
                            }
                            allRows.clear()
                            allRows.addAll(mergedRows)
                            lastScanError = null
                            reportCanceled = false
                            reportIncompleteReason = "部分模块扫描失败（成功 $succeededModules / 失败 ${errors.size}），请查看日志并重试"
                            rebuildModuleFilterOptions(moduleCounts)
                            updateFilterCounts()
                            applyFilters()
                            lastScopeTag = " [按映射分组 · $succeededModules/${mappings.size} 成功]"
                            updateSummary(lastScopeTag)
                            retryLink.isVisible = true
                            openLogLink.isVisible = true
                            if (visibleRows.isNotEmpty()) {
                                endpointTable.setRowSelectionInterval(0, 0)
                                renderSelectedDetail()
                            } else {
                                clearDetail()
                            }
                            DocSyncToolWindowFactory.appendOutput(
                                project,
                                "[GROUPED SCAN PARTIAL ERRORS]\n" + errors.joinToString("\n"),
                                highlightLogTab = true
                            )
                        }
                        GroupedScanOutcome.ALL_SUCCEEDED -> {
                            currentReport = mergedReport
                            boundContext = if (configSnapshot.isVerified) {
                                BoundReportContext(
                                    generation = myGen,
                                    scopeName = GROUPED_SCOPE_LABEL,
                                    snapshot = configSnapshot
                                )
                            } else {
                                null
                            }
                            allRows.clear()
                            allRows.addAll(mergedRows)
                            lastScanError = null
                            reportCanceled = false
                            reportIncompleteReason = null
                            rebuildModuleFilterOptions(moduleCounts)
                            updateFilterCounts()
                            applyFilters()
                            lastScopeTag = " [按映射分组 · ${mappings.size} 模块]"
                            updateSummary(lastScopeTag)
                            retryLink.isVisible = false
                            openLogLink.isVisible = false
                            if (visibleRows.isNotEmpty()) {
                                endpointTable.setRowSelectionInterval(0, 0)
                                renderSelectedDetail()
                            } else {
                                clearDetail()
                            }
                        }
                    }
                }
            }
        })
    }

    private fun loadReport(report: DriftReport, scopeTag: String, scopeTarget: ResolvedTarget? = null) {
        currentReport = report
        lastScopeTag = scopeTag
        allRows.clear()
        val moduleCounts = LinkedHashMap<String, Int>()
        for (ep in report.endpoints) {
            val modName = scopeTarget?.matchedRule ?: resolveModuleNameForFile(ep.sourceFile)
            if (modName.isNotEmpty()) {
                moduleCounts[modName] = (moduleCounts[modName] ?: 0) + 1
            }
            allRows.add(
                EndpointRow(
                    rowId = rowIdGenerator.getAndIncrement(),
                    drift = ep,
                    selected = !ep.isZombie,
                    moduleName = modName,
                    target = scopeTarget
                )
            )
        }
        rebuildModuleFilterOptions(moduleCounts)
        updateFilterCounts()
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
        scopeTag: String,
        configSnapshot: DocSyncConfigSnapshot? = null
    ) {
        val myGen = scanGeneration.incrementAndGet()
        activeScanScopeName = null
        // Always release busy state & re-enable controls if an external report replaces an in-flight scan
        setScanningState(false)

        val liveStateFp = DocSyncUiHelpers.computeStateFingerprint(DocSyncSettings.getInstance(project).state)
        if (configSnapshot == null || !configSnapshot.isVerified) {
            boundContext = null
            reportStaleReason = "外部导入报告缺少原始配置快照或配置文件不可读，已禁止直接写入，请重新扫描"
        } else if (liveStateFp != configSnapshot.stateFingerprint) {
            boundContext = null
            reportStaleReason = "当前文档源或模块映射配置已与该报告生成时不一致，已禁止写入，请重新扫描"
        } else {
            boundContext = BoundReportContext(
                generation = myGen,
                scopeName = moduleScopeBox.selectedItem as? String,
                snapshot = configSnapshot
            )
            reportStaleReason = null
            // Verify .docsyncrc.yaml content off EDT without blocking UI
            AppExecutorUtil.getAppExecutorService().execute {
                if (project.isDisposed || scanGeneration.get() != myGen) return@execute
                val verdict = ConfigSyncGuard.verifyAgainstLive(
                    expected = configSnapshot,
                    liveState = DocSyncSettings.getInstance(project).state,
                    projectBasePath = project.basePath
                )
                if (verdict is SyncGuardVerdict.Aborted) {
                    ApplicationManager.getApplication().invokeLater {
                        if (project.isDisposed || scanGeneration.get() != myGen) return@invokeLater
                        boundContext = null
                        reportStaleReason = verdict.reason
                        retryLink.isVisible = true
                        updateSelectionButtons()
                        renderSelectedDetail()
                    }
                }
            }
        }

        currentReport = report
        lastScopeTag = scopeTag
        lastScanError = null
        reportIncompleteReason = null
        reportCanceled = false
        retryLink.isVisible = reportStaleReason != null
        openLogLink.isVisible = false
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
                    rowId = rowIdGenerator.getAndIncrement(),
                    drift = item.drift,
                    selected = !item.drift.isZombie,
                    moduleName = modName,
                    target = item.target
                )
            )
        }
        rebuildModuleFilterOptions(moduleCounts)
        updateFilterCounts()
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
            updateResponsiveFilterChips()
        } finally {
            suppressModuleFilterEvent = false
        }
    }

    private fun applyFilters() {
        val sevFilter = when (activeSeverityFilter) {
            SeverityFilter.BREAKING -> "BREAKING"
            SeverityFilter.WARNING -> "WARNING"
            SeverityFilter.ZOMBIE -> "ZOMBIE"
            SeverityFilter.ALL -> null
        }
        val selectedModLabel = selectedResultModuleName()
        val query = searchField.text.trim()

        val prevSelectedRowId = selectedVisibleRow()?.rowId
        visibleRows.clear()
        for (row in allRows) {
            if (sevFilter != null && !row.drift.severity.equals(sevFilter, ignoreCase = true)) {
                continue
            }
            if (selectedModLabel != null && !row.moduleName.equals(selectedModLabel, ignoreCase = true)) {
                continue
            }
            if (!DocSyncUiHelpers.matchesEndpointQuery(row.drift, row.moduleName, query)) {
                continue
            }
            visibleRows.add(row)
        }
        updateResponsiveFilterChips()
        endpointTableModel.fireTableDataChanged()
        if (prevSelectedRowId != null) {
            val newIdx = visibleRows.indexOfFirst { it.rowId == prevSelectedRowId }
            if (newIdx >= 0) {
                endpointTable.setRowSelectionInterval(newIdx, newIdx)
            }
        }
        updateSelectionButtons()
        renderSelectedDetail()
        updateEmptyStates()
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

    private fun updateSummary(scopeTag: String = lastScopeTag) {
        if (reportStaleReason != null) {
            summaryLabel.text = reportStaleReason!!
            return
        }
        val r = currentReport ?: return
        if (reportIncompleteReason != null) {
            summaryLabel.text = reportIncompleteReason!!
            return
        }
        val syncedCount = allRows.count { it.synced }
        val syncedSuffix = if (syncedCount > 0) " · 本批次已同步 $syncedCount" else ""
        val foldedMod = if (!moduleFilterBox.isVisible) selectedResultModuleName() else null
        val foldedModSuffix = if (foldedMod != null) " · 结果模块: $foldedMod" else ""
        summaryLabel.text = if (r.driftedEndpoints == 0) {
            "✓ 已扫描 ${r.checkedEndpoints} 个接口$scopeTag，全部与文档一致"
        } else {
            "已扫描 ${r.checkedEndpoints} 个接口$scopeTag · 显示 ${visibleRows.size}/${allRows.size} 漂移$foldedModSuffix$syncedSuffix"
        }
    }

    private fun updateSelectionButtons() {
        val totalSelected = allRows.count { it.selected && !it.drift.isZombie }
        val visibleSelected = visibleRows.count { it.selected && !it.drift.isZombie }
        val hiddenSelected = (totalSelected - visibleSelected).coerceAtLeast(0)

        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured() && !reportCanceled && reportStaleReason == null && boundContext != null
        val disabledReason = when {
            reportStaleReason != null -> reportStaleReason
            reportCanceled -> "本次扫描已取消，结果不完整，请重新扫描后再同步"
            boundContext == null -> "请先完成扫描后再同步"
            else -> settings.syncDisabledReason()
        }

        syncSelectedBtn.text = "同步 ($totalSelected)"
        syncSelectedBtn.isEnabled = totalSelected > 0 && canSync
        syncSelectedBtn.toolTipText = when {
            !canSync -> disabledReason ?: "当前文档源不支持直接同步"
            totalSelected == 0 -> "请先勾选至少一个非僵尸接口"
            hiddenSelected > 0 -> "增量同步已勾选的 $totalSelected 个接口（含 $hiddenSelected 个当前被筛选隐藏）到 $platformName"
            else -> "增量同步已勾选的 $totalSelected 个接口到 $platformName"
        }
        previewSelectedBtn.isEnabled = totalSelected > 0 && reportStaleReason == null && boundContext != null
        previewSelectedBtn.toolTipText = if (hiddenSelected > 0) {
            "预览已勾选补丁（共 $totalSelected 个，含 $hiddenSelected 个被筛选隐藏）"
        } else {
            "预览已勾选接口补丁（$totalSelected 个）"
        }

        if (hiddenSelected > 0) {
            hiddenSelectedLabel.isVisible = true
            hiddenSelectedLabel.text = "筛选已隐藏 $hiddenSelected 条已勾选接口"
            hiddenSelectedLabel.toolTipText = "当前筛选条件隐藏了 $hiddenSelected 条已勾选接口；点击「同步」时仍会包含它们，请先确认或清除筛选。"
        } else {
            hiddenSelectedLabel.isVisible = false
        }

        val selectable = visibleRows.filter { !it.drift.isZombie }
        val allSelected = selectable.isNotEmpty() && selectable.all { it.selected }
        toggleSelectAllBtn.text = if (allSelected) "取消全选" else "全选"
        toggleSelectAllBtn.icon = if (allSelected) AllIcons.Actions.Unselectall else AllIcons.Actions.Selectall
        toggleSelectAllBtn.isEnabled = selectable.isNotEmpty()
        updateSummary()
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
        detailMethodBadge.text = ep.method.uppercase()
        detailMethodBadge.foreground = methodColor(ep.method)
        detailMethodBadge.isVisible = true

        currentDetailRawPath = ep.path
        detailHeaderPanel?.resetCachedPathWidth()
        renderDetailPathForAvailableWidth(detailPathComponent.width)
        val locationHint = buildString {
            append("${ep.method} ${ep.path}")
            if (row.moduleName.isNotBlank()) append("  ·  模块: ${row.moduleName}")
            if (ep.sourceFile.isNotBlank()) {
                append("\n源码: ${ep.sourceFile}")
                if (ep.line > 0) append(":${ep.line}")
            }
            append("\n（点击复制接口路径）")
        }
        detailPathComponent.toolTipText = locationHint
        detailPathComponent.cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)

        val sevText = localizeSeverity(if (row.synced) "SYNCED" else ep.severity)
        val modBadge = if (row.moduleName.isNotBlank()) " · 模块: ${row.moduleName}" else ""
        val metaText = "$sevText · ${ep.items.size} 处差异$modBadge"
        detailMetaLabel.text = metaText
        detailMetaLabel.toolTipText = metaText
        detailHeaderPanel?.revalidate()
        detailHeaderPanel?.repaint()

        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured() && !reportCanceled && reportStaleReason == null && boundContext != null
        val disabledReason = when {
            reportStaleReason != null -> reportStaleReason
            reportCanceled -> "本次扫描已取消，请重新扫描后再同步"
            boundContext == null -> "请先完成扫描后再同步"
            else -> settings.syncDisabledReason()
        }

        detailJumpBtn.isEnabled = !ep.isZombie
        detailCopyPathBtn.isEnabled = true
        detailSyncOneBtn.isEnabled = !ep.isZombie && canSync
        detailSyncOneBtn.toolTipText = when {
            ep.isZombie -> "僵尸接口无法从代码生成同步补丁"
            !canSync -> disabledReason ?: "当前文档源不支持直接同步"
            else -> "增量同步此接口到 $platformName"
        }
        detailPreviewOneBtn.isEnabled = !ep.isZombie && boundContext != null
        detailDiffBtn.isEnabled = boundContext != null
        detailMoreBtn.isEnabled = true

        detailTableModel.rowCount = 0
        val zh = useChineseUi()
        for (item in ep.items) {
            val transition = DocSyncUiHelpers.formatFieldTransition(item, zh)
            val fallbackMsg = localizeDriftMessage(item)
            val descCell = transition ?: fallbackMsg
            detailTableModel.addRow(
                arrayOf(
                    localizeSeverity(item.severity),
                    localizeChangeType(item.changeType),
                    item.path.ifBlank { "-" },
                    descCell
                )
            )
        }
        updateEmptyStates()
    }

    private fun renderDetailPathForAvailableWidth(availableWidth: Int) {
        val rawPath = currentDetailRawPath ?: return
        val baseFont = detailPathComponent.font ?: JBFont.label()
        val fmReg = detailPathComponent.getFontMetrics(baseFont)
        val fmBold = detailPathComponent.getFontMetrics(baseFont.deriveFont(Font.BOLD))
        val innerWidth = if (availableWidth > 0) {
            (availableWidth -
                detailPathComponent.insets.left -
                detailPathComponent.insets.right -
                detailPathComponent.ipad.left -
                detailPathComponent.ipad.right).coerceAtLeast(1)
        } else {
            0
        }
        val parts = if (innerWidth > 0 && fmReg != null && fmBold != null) {
            DocSyncUiHelpers.elidePathForWidth(
                rawPath = rawPath,
                availableWidth = innerWidth,
                measurePrefix = { fmReg.stringWidth(it) },
                measureTail = { fmBold.stringWidth(it) }
            )
        } else {
            DocSyncUiHelpers.splitPathSegments(rawPath)
        }
        detailPathComponent.clear()
        if (parts.prefix.isNotEmpty()) {
            detailPathComponent.append(parts.prefix, SimpleTextAttributes.GRAYED_ATTRIBUTES)
        }
        detailPathComponent.append(parts.tail, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
    }

    private fun clearDetail() {
        detailMethodBadge.text = ""
        detailMethodBadge.isVisible = false
        currentDetailRawPath = null
        detailHeaderPanel?.resetCachedPathWidth()
        detailPathComponent.clear()
        detailPathComponent.append("选择左侧任意接口查看漂移明细", SimpleTextAttributes.GRAYED_ATTRIBUTES)
        detailPathComponent.toolTipText = null
        detailPathComponent.cursor = Cursor.getDefaultCursor()
        detailMetaLabel.text = ""
        detailMetaLabel.toolTipText = null
        detailHeaderPanel?.revalidate()
        detailHeaderPanel?.repaint()
        detailJumpBtn.isEnabled = false
        detailCopyPathBtn.isEnabled = false
        detailSyncOneBtn.isEnabled = false
        detailPreviewOneBtn.isEnabled = false
        detailDiffBtn.isEnabled = false
        detailMoreBtn.isEnabled = false
        detailTableModel.rowCount = 0
        updateEmptyStates()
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
            updateFilterCounts()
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
            updateFilterCounts()
            applyFilters()
        }
    }

    private fun buildGroupSnapshots(rows: List<EndpointRow>): List<SyncGroupSnapshot> {
        val grouped = LinkedHashMap<ResolvedTarget?, MutableList<EndpointRowSnapshot>>()
        for (r in rows) {
            val list = grouped.getOrPut(r.target) { mutableListOf() }
            list.add(
                EndpointRowSnapshot(
                    rowId = r.rowId,
                    endpointKey = r.drift.key,
                    method = r.drift.method,
                    path = r.drift.path,
                    moduleName = r.moduleName,
                    sourceFile = r.drift.sourceFile
                )
            )
        }
        return grouped.entries.map { (target, snapRows) ->
            val label = target?.matchedRule
                ?: snapRows.map { it.moduleName }.filter { it.isNotBlank() }.distinct().singleOrNull()
                ?: "默认范围"
            SyncGroupSnapshot(target = target, label = label, rows = snapRows)
        }
    }

    private fun syncSelectedEndpoints() {
        val ctx = ensureBoundReportValidOnEdt() ?: return
        val selectedRows = allRows.filter { it.selected && !it.drift.isZombie }
        if (selectedRows.isEmpty()) return
        val visibleSelectedCount = visibleRows.count { it.selected && !it.drift.isZombie }
        val hiddenCount = (selectedRows.size - visibleSelectedCount).coerceAtLeast(0)
        val groups = buildGroupSnapshots(selectedRows)
        syncGroupsWithConfirm(ctx, groups, hiddenSelectedCount = hiddenCount)
    }

    private fun syncSingleRowWithConfirm(row: EndpointRow) {
        if (row.drift.isZombie) return
        val ctx = ensureBoundReportValidOnEdt() ?: return
        val groups = buildGroupSnapshots(listOf(row))
        syncGroupsWithConfirm(ctx, groups, hiddenSelectedCount = 0)
    }

    private fun previewSelectedEndpoints() {
        val ctx = ensureBoundReportValidOnEdt() ?: return
        val selectedRows = allRows.filter { it.selected && !it.drift.isZombie }
        if (selectedRows.isEmpty()) return
        val visibleSelectedCount = visibleRows.count { it.selected && !it.drift.isZombie }
        val hiddenCount = (selectedRows.size - visibleSelectedCount).coerceAtLeast(0)
        val groups = buildGroupSnapshots(selectedRows)
        val titleNote = buildString {
            append("已勾选 ${selectedRows.size} 个接口")
            if (groups.size > 1) append(" · 共 ${groups.size} 个目标分组")
            if (hiddenCount > 0) append("（含 $hiddenCount 个被筛选隐藏）")
        }
        previewGroups(ctx, groups, titleNote, hiddenSelectedCount = hiddenCount)
    }

    private fun previewSingleRow(row: EndpointRow) {
        if (row.drift.isZombie) return
        val ctx = ensureBoundReportValidOnEdt() ?: return
        val groups = buildGroupSnapshots(listOf(row))
        val label = row.drift.key + (row.target?.matchedRule?.let { " [$it]" }.orEmpty())
        previewGroups(ctx, groups, label, hiddenSelectedCount = 0)
    }

    private fun isLiveConfigStillMatching(ctx: BoundReportContext): Boolean {
        if (scanGeneration.get() != ctx.generation) return false
        val verdict = ConfigSyncGuard.verifyAgainstLive(
            expected = ctx.snapshot,
            liveState = DocSyncSettings.getInstance(project).state,
            projectBasePath = project.basePath
        )
        return verdict is SyncGuardVerdict.Allowed
    }

    private fun previewGroups(
        ctx: BoundReportContext,
        groups: List<SyncGroupSnapshot>,
        titleLabel: String,
        hiddenSelectedCount: Int
    ) {
        if (groups.isEmpty()) return
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val settings = DocSyncSettings.getInstance(project)
        val canSyncNow = settings.isSyncTargetConfigured() && !reportCanceled && reportStaleReason == null

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在按组生成补丁预览（${groups.size} 组）...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = groups.size == 1
                if (!isLiveConfigStillMatching(ctx)) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed && scanGeneration.get() == ctx.generation) {
                            invalidateReportForChange("文档源设置或 .docsyncrc.yaml 已变更，已中止预览，请重新扫描")
                        }
                    }
                    return
                }

                val previewTabs = mutableListOf<PatchPreviewGroupTab>()
                for ((idx, group) in groups.withIndex()) {
                    if (indicator.isCanceled || !isLiveConfigStillMatching(ctx)) return
                    if (groups.size > 1) {
                        indicator.text = "正在生成分组补丁 (${idx + 1}/${groups.size}): ${group.label} (${group.rows.size} 个接口)..."
                        indicator.fraction = idx.toDouble() / groups.size.toDouble()
                    }
                    val expectedKeys = group.rows.map { it.endpointKey }
                    val res = DocSyncCliRunner.runPatchMultiple(
                        project = project,
                        endpointFilters = expectedKeys,
                        syncTarget = false,
                        target = group.target,
                        indicator = indicator,
                        stateOverride = ctx.stateSnapshot
                    )
                    if (indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                        return
                    }
                    if (res.exitCode != 0) {
                        val err = res.stderr.ifBlank { res.stdout }.ifBlank { "补丁生成失败（退出码 ${res.exitCode}）" }
                        previewTabs.add(
                            PatchPreviewGroupTab(
                                groupLabel = group.label,
                                endpointCount = group.rows.size,
                                target = group.target,
                                patchJson = "",
                                errorMessage = err,
                                coverage = null
                            )
                        )
                    } else {
                        val coverage = DocSyncUiHelpers.validatePatchCoverage(expectedKeys, res.stdout)
                        previewTabs.add(
                            PatchPreviewGroupTab(
                                groupLabel = group.label,
                                endpointCount = group.rows.size,
                                target = group.target,
                                patchJson = res.stdout,
                                errorMessage = null,
                                coverage = coverage
                            )
                        )
                    }
                }
                indicator.fraction = 1.0

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed || scanGeneration.get() != ctx.generation) return@invokeLater
                    if (ensureBoundReportValidOnEdt() == null) return@invokeLater
                    PatchPreviewDialog.createGrouped(
                        project = project,
                        titleLabel = titleLabel,
                        groups = previewTabs,
                        onConfirmSync = if (canSyncNow) {
                            { syncGroupsWithConfirm(ctx, groups, hiddenSelectedCount = hiddenSelectedCount) }
                        } else {
                            null
                        },
                        hiddenSelectedCount = hiddenSelectedCount,
                        extraScopeNote = if (groups.size > 1) "跨 ${groups.size} 个目标分组（逐组独立预览与写入）" else null,
                        stateSnapshot = ctx.stateSnapshot
                    ).show()
                }
            }
        })
    }

    private fun syncGroupsWithConfirm(
        ctx: BoundReportContext,
        groups: List<SyncGroupSnapshot>,
        hiddenSelectedCount: Int
    ) {
        if (groups.isEmpty()) return
        if (scanGeneration.get() != ctx.generation) return
        if (ensureBoundReportValidOnEdt() == null) return

        val totalCount = groups.sumOf { it.rows.size }
        val platformName = DocSyncSettings.activePlatformDisplayName(ctx.stateSnapshot, project.basePath)

        val summary = buildString {
            if (groups.size > 1) {
                appendLine("确认按目标分组，将以下 $totalCount 个接口（跨 ${groups.size} 个目标分组）安全增量同步到 $platformName？")
            } else {
                appendLine("确认将以下 $totalCount 个接口安全增量同步到 $platformName？")
            }
            if (hiddenSelectedCount > 0) {
                appendLine("注意：其中 $hiddenSelectedCount 个已勾选接口当前被筛选隐藏，也会一并同步。")
            }
            appendLine()
            for (group in groups) {
                val targetDesc = DocSyncUiHelpers.describeEffectiveTargetLines(
                    state = ctx.stateSnapshot,
                    projectBasePath = project.basePath,
                    target = group.target
                )
                appendLine("• [${group.label}] ${group.rows.size} 个接口")
                for (ep in group.rows.take(6)) {
                    appendLine("    - ${ep.endpointKey}")
                }
                if (group.rows.size > 6) {
                    appendLine("    ... 等共 ${group.rows.size} 个接口")
                }
                for (line in targetDesc) {
                    appendLine("    $line")
                }
            }
            appendLine()
            appendLine("（仅增量更新选中接口，不会覆盖 $platformName 中未改动的接口）")
        }

        val choice = Messages.showYesNoDialog(
            project,
            summary,
            if (groups.size > 1) "确认分组增量同步到 $platformName" else "确认增量同步到 $platformName",
            "确认同步",
            "取消",
            Messages.getQuestionIcon()
        )
        if (choice != Messages.YES) return
        if (scanGeneration.get() != ctx.generation) return
        if (ensureBoundReportValidOnEdt() == null) return
        DocSyncPlatformSupport.saveAllDocumentsNow()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在同步 $totalCount 个接口到 $platformName...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = groups.size == 1
                val syncedRowIds = hashSetOf<Long>()
                val failedLogs = mutableListOf<String>()
                var canceled = false
                var abortedByConfigChange = false

                for ((idx, group) in groups.withIndex()) {
                    if (indicator.isCanceled) {
                        canceled = true
                        break
                    }
                    // Verify live config & .docsyncrc.yaml before EVERY group executes
                    if (!isLiveConfigStillMatching(ctx)) {
                        abortedByConfigChange = true
                        break
                    }
                    indicator.text = "正在同步 (${idx + 1}/${groups.size}): ${group.label} (${group.rows.size} 个接口)..."
                    if (groups.size > 1) {
                        indicator.fraction = idx.toDouble() / groups.size.toDouble()
                    }
                    val res = DocSyncCliRunner.runPatchMultiple(
                        project = project,
                        endpointFilters = group.rows.map { it.endpointKey },
                        syncTarget = true,
                        dryRun = false,
                        target = group.target,
                        indicator = indicator,
                        stateOverride = ctx.stateSnapshot,
                        preExecCheck = {
                            if (scanGeneration.get() != ctx.generation) {
                                "报告已切换或重新扫描，已中止旧批次写入"
                            } else {
                                when (val v = ConfigSyncGuard.verifyAgainstLive(
                                    ctx.snapshot,
                                    DocSyncSettings.getInstance(project).state,
                                    project.basePath
                                )) {
                                    is SyncGuardVerdict.Allowed -> null
                                    is SyncGuardVerdict.Aborted -> v.reason
                                }
                            }
                        }
                    )
                    if (res.exitCode == DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED) {
                        abortedByConfigChange = true
                        break
                    }
                    if (indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                        canceled = true
                        break
                    }
                    if (res.exitCode == 0) {
                        group.rows.forEach { syncedRowIds.add(it.rowId) }
                    } else {
                        failedLogs.add("[${group.label}] ${res.stderr.ifBlank { res.stdout }.ifBlank { "退出码 ${res.exitCode}" }}")
                    }
                }
                indicator.fraction = 1.0

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    val stillSameGen = (scanGeneration.get() == ctx.generation)
                    if (stillSameGen && syncedRowIds.isNotEmpty()) {
                        for (r in allRows) {
                            if (r.rowId in syncedRowIds) {
                                r.synced = true
                                r.selected = false
                            }
                        }
                        endpointTableModel.fireTableDataChanged()
                        updateSelectionButtons()
                        renderSelectedDetail()
                    }

                    when {
                        abortedByConfigChange -> {
                            val msg = "检测到配置或 .docsyncrc.yaml 已变更，已中止后续分组写入（已完成 ${syncedRowIds.size}/$totalCount 个接口）"
                            DocSyncToolWindowFactory.appendOutput(project, "[SYNC ABORTED] $msg\n", highlightLogTab = true)
                            if (stillSameGen) {
                                invalidateReportForChange(msg)
                            }
                        }
                        canceled -> {
                            val msg = "同步已取消（已完成 ${syncedRowIds.size}/$totalCount 个接口，剩余未同步）"
                            DocSyncToolWindowFactory.appendOutput(project, "[SYNC CANCELED] $msg\n", highlightLogTab = failedLogs.isNotEmpty())
                            if (stillSameGen) {
                                summaryLabel.text = msg
                            }
                        }
                        failedLogs.isEmpty() -> {
                            NotificationGroupManager.getInstance()
                                .getNotificationGroup("DocSync Notifications")
                                .createNotification(
                                    "DocSync 同步成功",
                                    "已成功增量同步 ${syncedRowIds.size} 个接口到 $platformName。",
                                    NotificationType.INFORMATION
                                )
                                .notify(project)
                            DocSyncToolWindowFactory.appendOutput(
                                project,
                                "[SYNC OK] (${syncedRowIds.size} endpoints → $platformName)\n"
                            )
                            if (stillSameGen) {
                                summaryLabel.text = "✓ 已同步 ${syncedRowIds.size} 个接口到 $platformName（可随时重新扫描刷新）"
                            }
                        }
                        else -> {
                            DocSyncToolWindowFactory.appendOutput(
                                project,
                                "[SYNC PARTIAL/FAILED]\n成功 ${syncedRowIds.size} 个，失败分组：\n" + failedLogs.joinToString("\n"),
                                highlightLogTab = true
                            )
                            if (stillSameGen) {
                                openLogLink.isVisible = true
                                summaryLabel.text = "同步存在失败：成功 ${syncedRowIds.size} 个，失败 ${failedLogs.size} 组（请查看日志）"
                            }
                        }
                    }
                }
            }
        })
    }

    private data class EndpointRow(
        val rowId: Long,
        val drift: EndpointDrift,
        var selected: Boolean,
        var synced: Boolean = false,
        val moduleName: String = "",
        val target: ResolvedTarget? = null
    )

    companion object {
        private const val GROUPED_SCOPE_LABEL = "按多模块映射分组扫描"

        private fun methodColor(method: String): Color = when (method.uppercase()) {
            "GET" -> JBColor(Color(0x1565C0), Color(0x589DF6))
            "POST" -> JBColor(Color(0x2E7D32), Color(0x6AAB73))
            "PUT", "PATCH" -> JBColor(Color(0xB26A00), Color(0xFFC66D))
            "DELETE" -> JBColor(Color(0xC62828), Color(0xFF6B68))
            else -> JBColor.foreground()
        }
    }

    private inner class EndpointTableModel : AbstractTableModel() {
        private val cols = arrayOf("选", "级别", "Method", "接口路径", "差异")

        override fun getRowCount(): Int = visibleRows.size
        override fun getColumnCount(): Int = cols.size
        override fun getColumnName(column: Int): String = cols[column]

        override fun getColumnClass(columnIndex: Int): Class<*> =
            if (columnIndex == 0) java.lang.Boolean::class.java else Any::class.java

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
                3 -> row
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

    private inner class EndpointPathCellRenderer : ColoredTableCellRenderer() {
        override fun customizeCellRenderer(
            table: JTable,
            value: Any?,
            selected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ) {
            ipad = JBUI.insets(0, 6)
            val epRow = value as? EndpointRow ?: return
            val ep = epRow.drift
            val parts = DocSyncUiHelpers.splitPathSegments(ep.path)
            if (parts.prefix.isNotEmpty()) {
                append(parts.prefix, if (selected) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_ATTRIBUTES)
            }
            append(parts.tail, SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES)
            if (epRow.moduleName.isNotBlank()) {
                append("  [${epRow.moduleName}]", if (selected) SimpleTextAttributes.REGULAR_ATTRIBUTES else SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
            }
            toolTipText = buildString {
                append("${ep.method} ${ep.path}")
                if (epRow.moduleName.isNotBlank()) append("  [${epRow.moduleName}]")
                if (ep.sourceFile.isNotBlank()) {
                    append(" — ${ep.sourceFile}")
                    if (ep.line > 0) append(":${ep.line}")
                }
            }
        }
    }

    private class TooltipTextCellRenderer : DefaultTableCellRenderer() {
        override fun getTableCellRendererComponent(
            table: JTable?,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            border = JBUI.Borders.empty(0, 6)
            toolTipText = value?.toString()?.takeIf { it.isNotBlank() }
            return c
        }
    }

    private class CountCellRenderer : DefaultTableCellRenderer() {
        init {
            horizontalAlignment = SwingConstants.RIGHT
        }

        override fun getTableCellRendererComponent(
            table: JTable?,
            value: Any?,
            isSelected: Boolean,
            hasFocus: Boolean,
            row: Int,
            column: Int
        ): Component {
            val c = super.getTableCellRendererComponent(table, value, isSelected, hasFocus, row, column)
            border = JBUI.Borders.empty(0, 6)
            if (!isSelected) {
                foreground = if (value?.toString() == "已同步") {
                    JBColor(Color(0x2E7D32), Color(0x6AAB73))
                } else {
                    UIUtil.getContextHelpForeground()
                }
            }
            return c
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
            border = JBUI.Borders.empty(0, 6)
            val txt = value?.toString().orEmpty()
            if (!isSelected) {
                foreground = when (txt.uppercase()) {
                    "BREAKING", "破坏性" -> JBColor(Color(0xC62828), Color(0xFF6B68))
                    "WARNING", "警告" -> JBColor(Color(0xB26A00), Color(0xFFC66D))
                    "SYNCED", "已同步" -> JBColor(Color(0x2E7D32), Color(0x6AAB73))
                    "ZOMBIE", "僵尸接口" -> JBColor(Color(0x6D5D7E), Color(0xA695B8))
                    else -> table?.foreground ?: JBColor.foreground()
                }
            }
            font = font.deriveFont(Font.BOLD)
            toolTipText = txt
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
            border = JBUI.Borders.empty(0, 6)
            val txt = value?.toString().orEmpty()
            if (!isSelected) {
                foreground = methodColor(txt)
            }
            font = font.deriveFont(Font.BOLD)
            toolTipText = "HTTP $txt"
            return c
        }
    }
}
