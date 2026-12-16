package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.DialogWrapper
import com.intellij.openapi.ui.Messages
import com.intellij.ui.ColoredTreeCellRenderer
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.concurrency.AppExecutorUtil
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.util.concurrent.ConcurrentHashMap
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JPanel
import javax.swing.JTree
import javax.swing.event.DocumentEvent
import javax.swing.event.DocumentListener
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath
import javax.swing.tree.TreeSelectionModel

class ApifoxFolderPickerDialog(
    private val project: Project,
    private val projectId: String,
    initialModuleId: String = "",
    private val baseUrl: String = "",
    private val tokenOverride: String = "",
    initialSelectedFolder: String = ""
) : DialogWrapper(project) {

    data class FolderNodeData(
        val name: String,
        val fullPath: String,
        val isNew: Boolean = false
    ) {
        override fun toString(): String = name
    }

    private val moduleIdField = JBTextField(initialModuleId, 12).apply {
        emptyText.text = "默认模块（留空）"
    }
    private val searchField = JBTextField().apply {
        emptyText.text = "搜索目录名称..."
    }
    private val statusLabel = JBLabel("正在加载 Apifox 目录树...")
    private val selectedPreviewLabel = JBLabel("当前选中：根目录")

    private val allEndpointFolders = LinkedHashSet<String>()
    private val allSchemaFolders = LinkedHashSet<String>()

    private val epRootNode = DefaultMutableTreeNode(FolderNodeData("根目录", ""))
    private val epTreeModel = DefaultTreeModel(epRootNode)
    private val epTree = createFolderTree(epTreeModel)

    private val schemaRootNode = DefaultMutableTreeNode(FolderNodeData("根目录", ""))
    private val schemaTreeModel = DefaultTreeModel(schemaRootNode)
    private val schemaTree = createFolderTree(schemaTreeModel)

    private val tabs = JBTabbedPane()

    var selectedFolderPath: String = initialSelectedFolder.trim().trim('/')
        private set

    var selectedModuleId: String = initialModuleId.trim()
        private set

    private val refreshBtn = JButton("🔄 刷新目录")

    init {
        title = "选择 Apifox 上传目录 — 项目 $projectId"
        setOKButtonText("确定")
        setCancelButtonText("取消")
        if (selectedFolderPath.isNotEmpty() && !selectedFolderPath.all { it.isDigit() }) {
            allEndpointFolders.add(selectedFolderPath)
        }
        init()
        loadFoldersFromApifox(forceRefresh = false)
    }

    private fun createFolderTree(model: DefaultTreeModel): Tree {
        return Tree(model).apply {
            selectionModel.selectionMode = TreeSelectionModel.SINGLE_TREE_SELECTION
            isRootVisible = true
            showsRootHandles = true
            cellRenderer = object : ColoredTreeCellRenderer() {
                override fun customizeCellRenderer(
                    tree: JTree,
                    value: Any?,
                    selected: Boolean,
                    expanded: Boolean,
                    leaf: Boolean,
                    row: Int,
                    hasFocus: Boolean
                ) {
                    val node = value as? DefaultMutableTreeNode ?: return
                    val data = node.userObject as? FolderNodeData ?: return
                    icon = AllIcons.Nodes.Folder
                    append(data.name, SimpleTextAttributes.REGULAR_ATTRIBUTES)
                    if (data.isNew) {
                        append("  (同步时自动创建)", SimpleTextAttributes.GRAYED_ITALIC_ATTRIBUTES)
                    }
                }
            }
            addTreeSelectionListener {
                updateSelectedFromActiveTree()
            }
            addMouseListener(object : MouseAdapter() {
                override fun mouseClicked(e: MouseEvent) {
                    if (e.clickCount == 2 && selectionPath != null) {
                        updateSelectedFromActiveTree()
                        doOKAction()
                    }
                }
            })
        }
    }

    override fun createCenterPanel(): JComponent {
        refreshBtn.addActionListener { loadFoldersFromApifox(forceRefresh = true) }
        val newFolderBtn = JButton("+ 新建目录 / 子目录").apply {
            addActionListener { promptCreateFolder() }
        }

        val topBar = JPanel(FlowLayout(FlowLayout.LEFT, 8, 4)).apply {
            add(JBLabel("Apifox 项目: $projectId"))
            add(JBLabel("模块 ID:"))
            add(moduleIdField)
            add(refreshBtn)
            add(newFolderBtn)
        }

        searchField.document.addDocumentListener(object : DocumentListener {
            override fun insertUpdate(e: DocumentEvent?) = rebuildTrees()
            override fun removeUpdate(e: DocumentEvent?) = rebuildTrees()
            override fun changedUpdate(e: DocumentEvent?) = rebuildTrees()
        })

        val searchRow = JPanel(BorderLayout(8, 0)).apply {
            add(JBLabel("搜索:"), BorderLayout.WEST)
            add(searchField, BorderLayout.CENTER)
        }

        val header = JPanel().apply {
            layout = BoxLayout(this, BoxLayout.Y_AXIS)
            add(topBar)
            add(searchRow)
        }

        tabs.addTab("接口目录", JBScrollPane(epTree))
        tabs.addTab("数据模型目录", JBScrollPane(schemaTree))
        tabs.addChangeListener { updateSelectedFromActiveTree() }

        val footer = JPanel(BorderLayout(8, 4)).apply {
            add(selectedPreviewLabel, BorderLayout.WEST)
            add(statusLabel, BorderLayout.EAST)
        }

        return JPanel(BorderLayout(0, 8)).apply {
            preferredSize = Dimension(680, 480)
            add(header, BorderLayout.NORTH)
            add(tabs, BorderLayout.CENTER)
            add(footer, BorderLayout.SOUTH)
        }
    }

    private fun cacheKey(mid: String): String =
        "${baseUrl.trim()}|${projectId.trim()}|${mid.trim()}"

    private fun loadFoldersFromApifox(forceRefresh: Boolean) {
        val mid = moduleIdField.text.trim()
        selectedModuleId = mid
        val key = cacheKey(mid)

        if (!forceRefresh) {
            val cached = folderCache[key]
            if (cached != null && (System.currentTimeMillis() - cached.fetchedAtMs) <= CACHE_TTL_MS) {
                applyLoadedFolders(cached.endpointFolders, cached.schemaFolders, fromCache = true)
                return
            }
        }

        rebuildTrees()
        refreshBtn.isEnabled = false
        statusLabel.text = "正在从 Apifox 拉取目录树..."

        AppExecutorUtil.getAppExecutorService().execute {
            val res = DocSyncCliRunner.fetchApifoxFolders(
                project = project,
                projectId = projectId,
                moduleId = mid,
                baseUrl = baseUrl,
                tokenOverride = tokenOverride
            )
            ApplicationManager.getApplication().invokeLater({
                refreshBtn.isEnabled = true
                if (isDisposed) return@invokeLater
                if (res.error != null) {
                    statusLabel.text = "拉取失败：${res.error}"
                    return@invokeLater
                }
                folderCache[key] = CachedFolders(
                    endpointFolders = res.endpointFolders,
                    schemaFolders = res.schemaFolders,
                    fetchedAtMs = System.currentTimeMillis()
                )
                applyLoadedFolders(res.endpointFolders, res.schemaFolders, fromCache = false)
            }, ModalityState.any())
        }
    }

    private fun applyLoadedFolders(epFolders: List<String>, scFolders: List<String>, fromCache: Boolean) {
        allEndpointFolders.clear()
        allEndpointFolders.addAll(epFolders)
        if (selectedFolderPath.isNotEmpty() && !selectedFolderPath.all { it.isDigit() }) {
            allEndpointFolders.add(selectedFolderPath)
        }
        allSchemaFolders.clear()
        allSchemaFolders.addAll(scFolders)
        rebuildTrees()
        val cacheHint = if (fromCache) "（缓存秒开，点刷新可同步最新）" else ""
        statusLabel.text = "已加载 ${epFolders.size} 个接口目录 · ${scFolders.size} 个模型目录$cacheHint"
    }

    private data class CachedFolders(
        val endpointFolders: List<String>,
        val schemaFolders: List<String>,
        val fetchedAtMs: Long
    )

    companion object {
        private const val CACHE_TTL_MS = 5 * 60 * 1000L // 5 minutes
        private val folderCache = ConcurrentHashMap<String, CachedFolders>()
    }

    private fun promptCreateFolder() {
        val currentBase = selectedFolderPath
        val prompt = if (currentBase.isEmpty()) {
            "在「根目录」下新建目录（支持多级路径，如：社区管理/评论模块）："
        } else {
            "在「$currentBase」下新建子目录（或输入新路径）："
        }
        val input = Messages.showInputDialog(
            project,
            prompt,
            "新建 Apifox 目录",
            Messages.getQuestionIcon()
        )?.trim()?.trim('/') ?: return
        if (input.isEmpty()) return

        val fullPath = if (currentBase.isEmpty()) input else "$currentBase/$input"
        if (tabs.selectedIndex == 0) {
            allEndpointFolders.add(fullPath)
        } else {
            allSchemaFolders.add(fullPath)
        }
        selectedFolderPath = fullPath
        rebuildTrees(newlyCreated = fullPath)
        statusLabel.text = "已添加新目录「$fullPath」（同步时由 Apifox 自动创建）"
    }

    private fun rebuildTrees(newlyCreated: String? = null) {
        val query = searchField.text.trim().lowercase()
        populateTree(epRootNode, epTreeModel, epTree, allEndpointFolders, query, newlyCreated)
        populateTree(schemaRootNode, schemaTreeModel, schemaTree, allSchemaFolders, query, newlyCreated)
        updatePreviewLabel()
    }

    private fun populateTree(
        root: DefaultMutableTreeNode,
        model: DefaultTreeModel,
        tree: Tree,
        folders: Collection<String>,
        query: String,
        newlyCreated: String?
    ) {
        root.removeAllChildren()
        val filtered = folders.filter { query.isEmpty() || it.lowercase().contains(query) }.sorted()
        val nodeByPath = LinkedHashMap<String, DefaultMutableTreeNode>()
        nodeByPath[""] = root

        for (full in filtered) {
            val segs = full.split('/').map { it.trim() }.filter { it.isNotEmpty() }
            var acc = ""
            var parent = root
            for (seg in segs) {
                acc = if (acc.isEmpty()) seg else "$acc/$seg"
                val existing = nodeByPath[acc]
                if (existing != null) {
                    parent = existing
                } else {
                    val isNew = newlyCreated != null && (acc == newlyCreated || newlyCreated.startsWith("$acc/"))
                    val child = DefaultMutableTreeNode(FolderNodeData(seg, acc, isNew))
                    parent.add(child)
                    nodeByPath[acc] = child
                    parent = child
                }
            }
        }
        model.reload()
        // Expand all rows for effortless browsing
        var r = 0
        while (r < tree.rowCount) {
            tree.expandRow(r)
            r++
        }
        val targetNode = nodeByPath[selectedFolderPath] ?: root
        tree.selectionPath = TreePath(targetNode.path)
    }

    private fun updateSelectedFromActiveTree() {
        val activeTree = if (tabs.selectedIndex == 0) epTree else schemaTree
        val node = activeTree.lastSelectedPathComponent as? DefaultMutableTreeNode
        val data = node?.userObject as? FolderNodeData
        selectedFolderPath = data?.fullPath.orEmpty()
        selectedModuleId = moduleIdField.text.trim()
        updatePreviewLabel()
    }

    private fun updatePreviewLabel() {
        val show = if (selectedFolderPath.isEmpty()) "根目录" else selectedFolderPath
        selectedPreviewLabel.text = "当前选中：$show"
    }

    override fun doOKAction() {
        updateSelectedFromActiveTree()
        super.doOKAction()
    }
}
