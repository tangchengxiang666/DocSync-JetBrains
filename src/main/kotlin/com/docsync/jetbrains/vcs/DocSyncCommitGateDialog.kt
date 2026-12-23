package com.docsync.jetbrains.vcs

import com.docsync.jetbrains.cli.DriftReport
import com.docsync.jetbrains.cli.EndpointDrift
import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.table.JBTable
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Dimension
import java.awt.Font
import java.awt.event.ActionEvent
import javax.swing.AbstractAction
import javax.swing.Action
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTable
import javax.swing.ListSelectionModel
import javax.swing.table.DefaultTableCellRenderer
import javax.swing.table.DefaultTableModel

/**
 * Theme-adaptive modal dialog shown before Git commit when DocSync detects BREAKING API drift.
 */
class DocSyncCommitGateDialog(
    project: Project,
    private val report: DriftReport,
    private val canSyncTarget: Boolean,
    private val syncDisabledReason: String?,
    private val platformName: String = "目标文档平台"
) : DialogWrapper(project, true) {

    enum class Decision {
        SYNC_AND_COMMIT,
        OPEN_TOOL_WINDOW,
        COMMIT_ANYWAY,
        CANCEL
    }

    var decision: Decision = Decision.CANCEL
        private set

    private val syncableCount: Int = report.endpoints.count { !it.isZombie }

    private val tableModel = object : DefaultTableModel(
        arrayOf("级别", "Method", "接口路径", "关键差异摘要"),
        0
    ) {
        override fun isCellEditable(row: Int, column: Int): Boolean = false
    }

    init {
        title = "DocSync 提交前契约门禁"
        setCancelButtonText("取消提交")
        populateRows()
        init()
    }

    private fun populateRows() {
        val sorted = report.endpoints.sortedWith(
            compareBy<EndpointDrift> { severityRank(it.severity) }
                .thenBy { it.path }
                .thenBy { it.method }
        )
        for (ep in sorted) {
            tableModel.addRow(
                arrayOf(
                    formatSeverity(ep.severity),
                    ep.method.uppercase(),
                    ep.path,
                    summarizeEndpoint(ep)
                )
            )
        }
    }

    override fun createCenterPanel(): JComponent {
        val root = JPanel(BorderLayout(0, JBUI.scale(10))).apply {
            preferredSize = Dimension(JBUI.scale(780), JBUI.scale(380))
            border = JBUI.Borders.empty(4, 2)
        }

        val headerPanel = JPanel(BorderLayout(JBUI.scale(10), 0)).apply {
            border = JBUI.Borders.compound(
                JBUI.Borders.customLine(JBColor.border(), 1),
                JBUI.Borders.empty(10, 12)
            )
            background = JBColor(Color(0xFFF8F6), Color(0x3A2525))
            isOpaque = true
        }

        val iconLabel = JBLabel(AllIcons.General.WarningDialog).apply {
            verticalAlignment = JBLabel.TOP
        }

        val titleLabel = JBLabel("检测到 ${report.breakingCount} 个接口存在破坏性 (BREAKING) 契约漂移").apply {
            font = font.deriveFont(Font.BOLD, font.size2D + 1f)
            foreground = JBColor(Color(0xB71C1C), Color(0xFF7B78))
        }

        val subtitleText = buildString {
            append("共检测 ${report.checkedEndpoints} 个受影响接口，发现 ${report.driftedEndpoints} 个漂移")
            append("（破坏性: ${report.breakingCount}")
            if (report.warningCount > 0) append(" · 警告: ${report.warningCount}")
            if (report.zombieCount > 0) append(" · 僵尸: ${report.zombieCount}")
            append("）。建议同步文档或核对差异后再提交，避免影响前端或下游调用方。")
        }
        val subtitleLabel = JBLabel(subtitleText).apply {
            foreground = UIUtil.getContextHelpForeground()
        }

        val textStack = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            isOpaque = false
            add(titleLabel)
            add(Box.createVerticalStrut(JBUI.scale(4)))
            add(subtitleLabel)
        }

        headerPanel.add(iconLabel, BorderLayout.WEST)
        headerPanel.add(textStack, BorderLayout.CENTER)

        val table = JBTable(tableModel).apply {
            setSelectionMode(ListSelectionModel.SINGLE_SELECTION)
            rowHeight = JBUI.scale(26)
            setShowGrid(false)
            intercellSpacing = Dimension(JBUI.scale(8), 0)
            columnModel.getColumn(0).apply {
                preferredWidth = JBUI.scale(86)
                maxWidth = JBUI.scale(100)
                cellRenderer = GateSeverityCellRenderer()
            }
            columnModel.getColumn(1).apply {
                preferredWidth = JBUI.scale(72)
                maxWidth = JBUI.scale(88)
                cellRenderer = GateMethodCellRenderer()
            }
            columnModel.getColumn(2).preferredWidth = JBUI.scale(260)
            columnModel.getColumn(3).preferredWidth = JBUI.scale(340)
        }

        val scrollPane = JBScrollPane(table).apply {
            border = JBUI.Borders.customLine(JBColor.border(), 1)
        }

        root.add(headerPanel, BorderLayout.NORTH)
        root.add(scrollPane, BorderLayout.CENTER)
        return root
    }

    override fun createActions(): Array<Action> {
        val syncAction = object : DialogWrapperAction("一键同步到 $platformName 并提交") {
            init {
                putValue(Action.SMALL_ICON, AllIcons.Actions.Upload)
                val enabled = canSyncTarget && syncableCount > 0
                isEnabled = enabled
                if (!enabled) {
                    val reason = syncDisabledReason
                        ?: if (syncableCount == 0) "当前漂移仅包含僵尸接口，无需同步" else "未配置可同步的文档平台"
                    putValue(Action.SHORT_DESCRIPTION, reason)
                } else {
                    putValue(Action.SHORT_DESCRIPTION, "增量同步本次漂移的 $syncableCount 个接口到 $platformName，成功后自动继续提交")
                }
            }

            override fun doAction(e: ActionEvent?) {
                decision = Decision.SYNC_AND_COMMIT
                close(OK_EXIT_CODE)
            }
        }

        val viewDiffAction = object : DialogWrapperAction("查看比对面板 / Diff") {
            init {
                putValue(Action.SMALL_ICON, AllIcons.Actions.Diff)
                putValue(Action.SHORT_DESCRIPTION, "暂缓本次提交，并在底部 DocSync 面板直接查看本次扫描结果与左右差异")
            }

            override fun doAction(e: ActionEvent?) {
                decision = Decision.OPEN_TOOL_WINDOW
                close(OK_EXIT_CODE)
            }
        }

        val commitAnywayAction = object : AbstractAction("仍要提交") {
            init {
                putValue(Action.SHORT_DESCRIPTION, "忽略本次契约漂移告警并立即继续 Git 提交")
            }

            override fun actionPerformed(e: ActionEvent?) {
                decision = Decision.COMMIT_ANYWAY
                close(OK_EXIT_CODE)
            }
        }

        cancelAction.putValue(DEFAULT_ACTION, true)
        return arrayOf(syncAction, viewDiffAction, commitAnywayAction, cancelAction)
    }

    private fun severityRank(severity: String): Int = when (severity.uppercase()) {
        "BREAKING" -> 0
        "WARNING" -> 1
        "ZOMBIE" -> 2
        else -> 3
    }

    private fun formatSeverity(severity: String): String = when (severity.uppercase()) {
        "BREAKING" -> "破坏性"
        "WARNING" -> "警告"
        "ZOMBIE" -> "僵尸接口"
        else -> severity.uppercase()
    }

    private fun summarizeEndpoint(ep: EndpointDrift): String {
        if (ep.items.isEmpty()) return "存在契约漂移"
        val first = ep.items.first()
        val head = if (first.path.isNotBlank() && first.path != "endpoint") {
            "${first.path}: ${first.message}"
        } else {
            first.message
        }
        return if (ep.items.size > 1) {
            "$head （等共 ${ep.items.size} 项差异）"
        } else {
            head
        }
    }

    private class GateSeverityCellRenderer : DefaultTableCellRenderer() {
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
                    "ZOMBIE", "僵尸接口" -> JBColor.GRAY
                    else -> table?.foreground ?: JBColor.foreground()
                }
            }
            font = font.deriveFont(Font.BOLD)
            return c
        }
    }

    private class GateMethodCellRenderer : DefaultTableCellRenderer() {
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
