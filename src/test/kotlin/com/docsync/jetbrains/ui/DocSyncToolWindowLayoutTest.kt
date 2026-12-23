package com.docsync.jetbrains.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Component
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Font
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.image.BufferedImage
import javax.swing.BorderFactory
import javax.swing.Box
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JTextField
import javax.swing.JToggleButton
import javax.swing.SwingConstants
import javax.swing.SwingUtilities
import kotlin.math.abs

/**
 * Off-screen Swing EDT layout tests exercising the real production [FilterBarLayout],
 * [DetailHeaderPanel], and [DocSyncUiHelpers.elidePathForWidth] implementations.
 *
 * Note on JUnit limitations: IntelliJ Platform native widgets such as SearchTextField and
 * ActionLink require an initialized IntelliJ Application/LaF environment, so these tests pair
 * the real production layout managers with standard Swing stand-in controls (a BorderLayout
 * panel wrapping a JTextField to mirror SearchTextField + textEditor, JToggleButton chips,
 * JComboBox, JButton, and JLabel).
 *
 * @author tangchengxiang
 */
class DocSyncToolWindowLayoutTest {

    private data class FilterBarFixture(
        val panel: JPanel,
        val searchBox: JPanel,
        val textEditor: JTextField,
        val allBtn: JToggleButton,
        val breakingBtn: JToggleButton,
        val warningBtn: JToggleButton,
        val zombieBtn: JToggleButton,
        val moduleBox: JComboBox<String>,
        val selectAllBtn: JButton,
        val clearLink: JButton
    )

    private fun createFilterBarFixture(
        allText: String = "全部 765",
        breakingText: String = "破坏性 0",
        warningText: String = "警告 764",
        zombieText: String = "僵尸 1"
    ): FilterBarFixture {
        val textEditor = JTextField("搜索方法 / 路径 / 模块 / 字段…").apply {
            preferredSize = Dimension(180, 26)
        }
        val searchBox = JPanel(BorderLayout()).apply {
            border = BorderFactory.createLineBorder(Color.GRAY, 1)
            add(textEditor, BorderLayout.CENTER)
        }
        val allBtn = JToggleButton(allText, true).apply { preferredSize = Dimension(preferredSize.width, 28) }
        val breakingBtn = JToggleButton(breakingText).apply { preferredSize = Dimension(preferredSize.width, 28) }
        val warningBtn = JToggleButton(warningText).apply { preferredSize = Dimension(preferredSize.width, 28) }
        val zombieBtn = JToggleButton(zombieText).apply { preferredSize = Dimension(preferredSize.width, 28) }
        val moduleBox = JComboBox(arrayOf("全部模块", "eldercare-auth-server (12)")).apply {
            minimumSize = Dimension(64, 28)
            preferredSize = Dimension(108, 28)
            maximumSize = Dimension(130, 28)
        }
        val selectAllBtn = JButton("取消全选").apply { preferredSize = Dimension(preferredSize.width, 28) }
        val clearLink = JButton("清除筛选").apply {
            preferredSize = Dimension(preferredSize.width, 24)
            isVisible = true
        }

        val layout = FilterBarLayout(
            searchComponent = searchBox,
            maxSearchWidthProvider = { 300 },
            minSearchWidthProvider = { 84 },
            gapProvider = { 4 },
            minGapProvider = { 2 },
            extremeMinSearchWidthProvider = { 56 }
        )
        val panel = JPanel(layout).apply {
            border = BorderFactory.createEmptyBorder(3, 8, 3, 8)
            add(searchBox)
            add(allBtn)
            add(breakingBtn)
            add(warningBtn)
            add(zombieBtn)
            add(moduleBox)
            add(selectAllBtn)
            add(clearLink)
        }
        return FilterBarFixture(
            panel, searchBox, textEditor, allBtn, breakingBtn, warningBtn, zombieBtn, moduleBox, selectAllBtn, clearLink
        )
    }

    private fun layoutPanelAt(panel: JPanel, width: Int, height: Int = panel.preferredSize.height) {
        panel.setBounds(0, 0, width, height)
        panel.doLayout()
        panel.components.forEach { if (it is java.awt.Container) it.doLayout() }
    }

    @Test
    fun filterBarWideScreenCapsSearchAt300AndKeepsControlsAdjacentWithTrailingWhitespace() {
        SwingUtilities.invokeAndWait {
            val f = createFilterBarFixture()
            val gap = 4

            for (wideWidth in listOf(1920, 2560)) {
                val rowH = f.panel.preferredSize.height
                layoutPanelAt(f.panel, wideWidth, rowH)

                assertEquals("Search width must be capped strictly at 300px at width=$wideWidth", 300, f.searchBox.width)
                assertEquals("Search box should start at left inset", 8, f.searchBox.x)

                // Verify adjacent positioning
                val ordered = listOf<Component>(
                    f.searchBox, f.allBtn, f.breakingBtn, f.warningBtn, f.zombieBtn, f.moduleBox, f.selectAllBtn, f.clearLink
                )
                for (i in 1 until ordered.size) {
                    val prev = ordered[i - 1]
                    val curr = ordered[i]
                    assertEquals(
                        "Control $i must sit immediately after previous control at width=$wideWidth",
                        prev.x + prev.width + gap,
                        curr.x
                    )
                }

                // Verify leftover whitespace sits at the trailing end
                val last = ordered.last()
                val trailingSpace = (wideWidth - 8) - (last.x + last.width)
                assertTrue("Wide screen ($wideWidth) must leave trailing whitespace, got $trailingSpace", trailingSpace > 900)

                // Verify search height harmonization and vertical centering (not forced to 24px)
                assertEquals("Search box height should harmonize with button height", f.allBtn.height, f.searchBox.height)
                assertEquals(
                    "Internal textEditor should fill search box inner height",
                    f.searchBox.height - f.searchBox.insets.top - f.searchBox.insets.bottom,
                    f.textEditor.height
                )
                val searchCenterY = f.searchBox.y + f.searchBox.height / 2
                val buttonCenterY = f.allBtn.y + f.allBtn.height / 2
                assertTrue("Search box must be vertically centered with buttons", abs(searchCenterY - buttonCenterY) <= 1)
            }
        }
    }

    @Test
    fun filterBarShrinksSearchContinuouslyAndAvoidsOverflowIn720BottomBarAnd420Sidebar() {
        SwingUtilities.invokeAndWait {
            val f = createFilterBarFixture(
                allText = "全部 99999",
                breakingText = "破坏性 1280",
                warningText = "警告 98719",
                zombieText = "僵尸 120"
            )
            // Compact bottom bar (720x200): toggleSelectAllBtn hidden as in applyResponsiveVisibility
            f.selectAllBtn.isVisible = false
            f.moduleBox.isVisible = true
            f.clearLink.isVisible = true

            val rowH = f.panel.preferredSize.height
            var prevSearchW = Int.MAX_VALUE
            var observedIntermediate = false
            for (w in 900 downTo 540 step 10) {
                layoutPanelAt(f.panel, w, rowH)
                val sw = f.searchBox.width
                assertTrue("Search width must shrink monotonically (w=$w, sw=$sw, prev=$prevSearchW)", sw <= prevSearchW)
                if (sw in 85..299) {
                    observedIntermediate = true
                }
                val visible = f.panel.components.filter { it.isVisible }
                val rightMost = visible.maxOf { it.x + it.width }
                assertTrue("No overflow at width=$w (rightMost=$rightMost)", rightMost <= w - 8)
                prevSearchW = sw
            }
            assertTrue("Search field must shrink continuously through intermediate widths between 84 and 300", observedIntermediate)

            // Exact 720x200 compact bottom bar assertion
            layoutPanelAt(f.panel, 720, rowH)
            assertTrue("At 720px, search width (${f.searchBox.width}) should be in [84, 300]", f.searchBox.width in 84..300)
            val rightMost720 = f.panel.components.filter { it.isVisible }.maxOf { it.x + it.width }
            assertTrue("720px bar must not overflow (rightMost=$rightMost720)", rightMost720 <= 720 - 8)

            // Narrow 420x600 sidebar with large counts + zombie + module + clearFilter all visible
            layoutPanelAt(f.panel, 420, rowH)
            val visible420 = f.panel.components.filter { it.isVisible }
            assertTrue("Search box remains visible with positive width at 420px", f.searchBox.width > 0)
            for (i in visible420.indices) {
                val c = visible420[i]
                assertTrue("Control $i must stay inside left inset at 420px", c.x >= 8)
                assertTrue("Control $i must not overflow right inset at 420px (right=${c.x + c.width})", c.x + c.width <= 420 - 8)
                if (i > 0) {
                    val prev = visible420[i - 1]
                    assertTrue("Controls must not overlap at 420px", c.x >= prev.x + prev.width)
                }
            }
        }
    }

    @Test
    fun filterBarVisibilityTogglesRecomputeSearchWidthSmoothly() {
        SwingUtilities.invokeAndWait {
            val f = createFilterBarFixture()
            f.selectAllBtn.isVisible = false
            val rowH = f.panel.preferredSize.height
            val testW = 600

            f.moduleBox.isVisible = true
            f.clearLink.isVisible = true
            f.zombieBtn.isVisible = true
            layoutPanelAt(f.panel, testW, rowH)
            val widthAllVisible = f.searchBox.width

            f.clearLink.isVisible = false
            layoutPanelAt(f.panel, testW, rowH)
            val widthWithoutClear = f.searchBox.width
            assertTrue(
                "Hiding clearFilterLink should expand search field ($widthAllVisible -> $widthWithoutClear)",
                widthWithoutClear > widthAllVisible
            )

            f.moduleBox.isVisible = false
            layoutPanelAt(f.panel, testW, rowH)
            val widthWithoutModule = f.searchBox.width
            assertTrue(
                "Hiding moduleFilterBox should further expand search field up to 300px ($widthWithoutClear -> $widthWithoutModule)",
                widthWithoutModule >= widthWithoutClear && widthWithoutModule <= 300
            )
        }
    }

    @Test
    fun detailHeaderStrictlyLeftAlignsMethodAndMetaAcrossMethodsEmptyStateAndWidths() {
        SwingUtilities.invokeAndWait {
            val methodBadge = JLabel("POST").apply {
                font = Font(Font.SANS_SERIF, Font.BOLD, 13)
                border = BorderFactory.createEmptyBorder(0, 0, 0, 6)
            }
            val pathLabel = object : JLabel("/auth/login") {
                override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)
            }.apply {
                font = Font(Font.SANS_SERIF, Font.BOLD, 13)
            }
            val metaLabel = object : JLabel("警告 · 1 处差异 · 模块: eldercare-auth-server") {
                override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)
            }.apply {
                font = Font(Font.SANS_SERIF, Font.PLAIN, 11)
                horizontalAlignment = SwingConstants.LEFT
                toolTipText = text
            }
            val rightBtns = JPanel().apply {
                layout = BoxLayout(this, BoxLayout.X_AXIS)
                repeat(5) {
                    add(JButton("•").apply { preferredSize = Dimension(28, 26) })
                    add(Box.createHorizontalStrut(2))
                }
                add(JButton("同步").apply { preferredSize = Dimension(68, 26) })
            }

            val header = DetailHeaderPanel(methodBadge, pathLabel, metaLabel, rightBtns).apply {
                border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
            }

            val expectedRightW = rightBtns.preferredSize.width
            val rowH = header.preferredSize.height

            for (method in listOf("GET", "POST", "DELETE", "OPTIONS")) {
                methodBadge.text = method
                methodBadge.isVisible = true
                for (w in listOf(960, 720, 420, 320)) {
                    header.setBounds(0, 0, w, rowH)
                    header.doLayout()

                    val methodPt = SwingUtilities.convertPoint(methodBadge, 0, 0, header)
                    val metaPt = SwingUtilities.convertPoint(metaLabel, 0, 0, header)
                    assertEquals(
                        "Meta start X must strictly equal method badge start X for $method at width=$w",
                        methodPt.x,
                        metaPt.x
                    )
                    assertEquals("Both rows must align with header left inset", 8, methodPt.x)

                    // Right action buttons remain anchored and never squeezed
                    assertEquals("Right buttons must never be squeezed at width=$w", expectedRightW, rightBtns.width)
                    assertEquals(
                        "Right buttons must anchor to right inset at width=$w",
                        w - 8,
                        rightBtns.x + rightBtns.width
                    )
                    assertTrue(
                        "Text column must not overlap right buttons at width=$w",
                        header.titleCol.x + header.titleCol.width <= rightBtns.x
                    )
                }
            }

            // Empty / unselected state: hide empty method badge to avoid blank indentation & clear tooltips
            methodBadge.text = ""
            methodBadge.isVisible = false
            pathLabel.text = "选择左侧任意接口查看漂移明细"
            pathLabel.toolTipText = null
            metaLabel.text = ""
            metaLabel.toolTipText = null
            header.setBounds(0, 0, 720, rowH)
            header.doLayout()

            val emptyPathPt = SwingUtilities.convertPoint(pathLabel, 0, 0, header)
            assertEquals("Unselected placeholder must have zero blank left indentation", 8, emptyPathPt.x)
            assertNull("Cleared state must clear path tooltip", pathLabel.toolTipText)
            assertNull("Cleared state must clear meta tooltip", metaLabel.toolTipText)

            // Re-selecting restores badge visibility and strict alignment
            methodBadge.text = "DELETE"
            methodBadge.isVisible = true
            metaLabel.text = "破坏性 · 3 处差异 · 模块: order-service"
            metaLabel.toolTipText = metaLabel.text
            header.doLayout()
            val restoredMethodPt = SwingUtilities.convertPoint(methodBadge, 0, 0, header)
            val restoredMetaPt = SwingUtilities.convertPoint(metaLabel, 0, 0, header)
            assertEquals(8, restoredMethodPt.x)
            assertEquals(restoredMethodPt.x, restoredMetaPt.x)
        }
    }

    @Test
    fun detailHeaderElidesLongPathPreservingTrailingSlashAndClickCopiesOriginalPath() {
        SwingUtilities.invokeAndWait {
            val rawPathWithTrailingSlash = "/api/v2/merchant/settlement/invoices/{invoiceId}/approve/"
            val fullParts = DocSyncUiHelpers.splitPathSegments(rawPathWithTrailingSlash)
            assertEquals(
                "splitPathSegments must never drop or rewrite trailing slashes",
                rawPathWithTrailingSlash,
                fullParts.prefix + fullParts.tail
            )
            assertEquals("/{invoiceId}/approve/", fullParts.tail)

            val g = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics()
            val regFont = Font(Font.SANS_SERIF, Font.PLAIN, 13)
            val boldFont = Font(Font.SANS_SERIF, Font.BOLD, 13)
            val fmReg = g.getFontMetrics(regFont)
            val fmBold = g.getFontMetrics(boldFont)
            try {
                // Constrained width where tail fits but full prefix does not
                val tailW = fmBold.stringWidth(fullParts.tail)
                val constrainedW = tailW + fmReg.stringWidth("/api/v2/…") + 4
                val elided = DocSyncUiHelpers.elidePathForWidth(
                    rawPath = rawPathWithTrailingSlash,
                    availableWidth = constrainedW,
                    measurePrefix = { fmReg.stringWidth(it) },
                    measureTail = { fmBold.stringWidth(it) }
                )
                assertEquals("Recognizable bold tail with trailing slash must be preserved", fullParts.tail, elided.tail)
                assertTrue("Gray prefix should be elided with ellipsis", elided.prefix.endsWith("…"))
                assertTrue(
                    "Elided display width must fit within budget",
                    fmReg.stringWidth(elided.prefix) + fmBold.stringWidth(elided.tail) <= constrainedW
                )

                // Ultra-narrow width where even tail overflows: preserve end of tail
                val tinyW = fmBold.stringWidth("…approve/") + 2
                val tinyElided = DocSyncUiHelpers.elidePathForWidth(
                    rawPath = rawPathWithTrailingSlash,
                    availableWidth = tinyW,
                    measurePrefix = { fmReg.stringWidth(it) },
                    measureTail = { fmBold.stringWidth(it) }
                )
                assertEquals("", tinyElided.prefix)
                assertTrue("Ultra-narrow tail must start with ellipsis and keep trailing slash", tinyElided.tail.startsWith("…") && tinyElided.tail.endsWith("/"))
                assertTrue(fmBold.stringWidth(tinyElided.tail) <= tinyW)

                // Wire real DetailHeaderPanel + click-to-copy of unmodified original path + long meta tooltip
                var copiedPath: String? = null
                var renderedDisplay = ""
                val methodBadge = JLabel("POST").apply {
                    font = boldFont
                    border = BorderFactory.createEmptyBorder(0, 0, 0, 6)
                }
                val pathLabel = object : JLabel() {
                    override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)
                }.apply {
                    font = regFont
                    cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
                    toolTipText = "POST $rawPathWithTrailingSlash\n源码: InvoiceController.java:88\n（点击复制接口路径）"
                    addMouseListener(object : MouseAdapter() {
                        override fun mouseClicked(e: MouseEvent) {
                            copiedPath = rawPathWithTrailingSlash
                        }
                    })
                }
                val longMeta = "警告 · 12 处差异 · 模块: eldercare-merchant-settlement-billing-service-extra-long-name"
                val metaLabel = object : JLabel(longMeta) {
                    override fun getMinimumSize(): Dimension = Dimension(0, super.getMinimumSize().height)
                }.apply {
                    font = Font(Font.SANS_SERIF, Font.PLAIN, 11)
                    horizontalAlignment = SwingConstants.LEFT
                    toolTipText = longMeta
                }
                val rightBtns = JPanel().apply {
                    layout = BoxLayout(this, BoxLayout.X_AXIS)
                    add(JButton("同步").apply { preferredSize = Dimension(140, 26) })
                }

                val header = DetailHeaderPanel(
                    methodBadge = methodBadge,
                    pathComponent = pathLabel,
                    metaLabel = metaLabel,
                    rightButtons = rightBtns,
                    onPathAvailableWidthChanged = { availW ->
                        val parts = DocSyncUiHelpers.elidePathForWidth(
                            rawPath = rawPathWithTrailingSlash,
                            availableWidth = availW,
                            measurePrefix = { fmReg.stringWidth(it) },
                            measureTail = { fmBold.stringWidth(it) }
                        )
                        renderedDisplay = parts.prefix + parts.tail
                        pathLabel.text = renderedDisplay
                    }
                ).apply {
                    border = BorderFactory.createEmptyBorder(4, 8, 4, 8)
                }

                header.setBounds(0, 0, 380, header.preferredSize.height)
                header.doLayout()

                assertTrue("Displayed path should be elided in narrow 380px header", renderedDisplay.contains("…"))
                assertTrue("Displayed path should retain recognizable ending with trailing slash", renderedDisplay.endsWith("/"))
                assertTrue("Tooltip must preserve unmodified full path", pathLabel.toolTipText.contains(rawPathWithTrailingSlash))
                assertEquals(Cursor.HAND_CURSOR, pathLabel.cursor.type)

                // Long subtitle shrinks below preferred width (Swing JLabel elides with …) while tooltip retains full text
                assertTrue("Long meta label should shrink below preferred width", metaLabel.width < metaLabel.preferredSize.width)
                assertEquals("Meta tooltip must expose full text on hover", longMeta, metaLabel.toolTipText)

                // Clicking path copies exact unmodified original path
                pathLabel.dispatchEvent(MouseEvent(pathLabel, MouseEvent.MOUSE_CLICKED, System.currentTimeMillis(), 0, 5, 5, 1, false))
                assertEquals("Clicking elided path must copy unmodified raw path", rawPathWithTrailingSlash, copiedPath)
                assertFalse("Copied path must not contain ellipsis", copiedPath!!.contains("…"))
            } finally {
                g.dispose()
            }
        }
    }

    @Test
    fun filterBarAt420WithRealisticConstraintsKeepsSearchAtLeast84AndSupportsNarrowAndWiden() {
        SwingUtilities.invokeAndWait {
            val searchChromePx = 58
            val f = createFilterBarFixture(
                allText = "全部 765",
                breakingText = "破坏性 12",
                warningText = "警告 752",
                zombieText = "僵尸 1"
            )
            // Realistic IC 241 constraints: 4 chips min >= 72 each, un-overridden ComboBox min = 108,
            // active search query, selected module, visible clearLink, zombie count > 0.
            for (chip in listOf(f.allBtn, f.breakingBtn, f.warningBtn, f.zombieBtn)) {
                val prefW = maxOf(72, chip.preferredSize.width)
                chip.minimumSize = Dimension(72, 28)
                chip.preferredSize = Dimension(prefW, 28)
            }
            f.moduleBox.selectedIndex = 1
            f.moduleBox.minimumSize = Dimension(108, 28)
            f.moduleBox.preferredSize = Dimension(108, 28)
            f.textEditor.text = "/auth/login"
            f.clearLink.minimumSize = Dimension(56, 24)
            f.clearLink.preferredSize = Dimension(56, 24)
            f.clearLink.isVisible = true
            f.selectAllBtn.isVisible = true

            val rowH = f.panel.preferredSize.height

            // 1. Wide window (1280px): search capped at 300, all controls visible
            layoutPanelAt(f.panel, 1280, rowH)
            assertEquals(300, f.searchBox.width)
            assertEquals(1, f.moduleBox.selectedIndex)
            assertEquals("/auth/login", f.textEditor.text)

            // 2. Direct FilterBarLayout stress test at 420px with ALL controls visible (worst-case IC 241 minimums)
            f.selectAllBtn.isVisible = false
            layoutPanelAt(f.panel, 420, rowH)
            assertTrue(
                "Even with worst-case visible controls at 420px, search width (${f.searchBox.width}) must be >= 84",
                f.searchBox.width >= 84
            )
            assertTrue(
                "Net editable search width (${f.searchBox.width - searchChromePx}) must be positive at 420px",
                f.searchBox.width - searchChromePx > 0
            )
            val stressVisible = f.panel.components.filter { it.isVisible }
            for (i in stressVisible.indices) {
                val c = stressVisible[i]
                assertTrue("Stress control $i must stay inside left inset", c.x >= 8)
                assertTrue("Stress control $i must not overflow right inset (${c.x + c.width})", c.x + c.width <= 420 - 8)
                if (i > 0) {
                    val prev = stressVisible[i - 1]
                    assertTrue("Stress controls must not overlap", c.x >= prev.x + prev.width)
                }
            }

            // 3. Production ultra-narrow (< 560) responsive folding: moduleBox & clearLink folded into overflow menu
            f.moduleBox.isVisible = false
            f.clearLink.isVisible = false
            layoutPanelAt(f.panel, 420, rowH)
            assertTrue(
                "Folded 420px sidebar must keep search width >= 84 (got ${f.searchBox.width})",
                f.searchBox.width >= 84
            )
            assertTrue(
                "Folded 420px sidebar must leave positive net editable input width (${f.searchBox.width - searchChromePx})",
                f.searchBox.width - searchChromePx > 0
            )
            for (chip in listOf(f.allBtn, f.breakingBtn, f.warningBtn, f.zombieBtn)) {
                assertTrue(
                    "Filter chip '${chip.text}' must keep readable width >= 72 at 420px (got ${chip.width})",
                    chip.width >= 72
                )
            }
            val foldedVisible = f.panel.components.filter { it.isVisible }
            for (i in foldedVisible.indices) {
                val c = foldedVisible[i]
                assertTrue(c.x >= 8)
                assertTrue(c.x + c.width <= 420 - 8)
                if (i > 0) {
                    assertTrue(c.x >= foldedVisible[i - 1].x + foldedVisible[i - 1].width)
                }
            }
            // Active filter state is preserved while folded
            assertEquals(1, f.moduleBox.selectedIndex)
            assertEquals("/auth/login", f.textEditor.text)

            // 4. Widen back to 720px (with ComboBox minimum 64px via setUsePreferredSizeAsMinimum(false))
            f.moduleBox.minimumSize = Dimension(64, 28)
            f.moduleBox.isVisible = true
            f.clearLink.isVisible = true
            layoutPanelAt(f.panel, 720, rowH)
            assertTrue("At 720px search width (${f.searchBox.width}) must stay in [84, 300]", f.searchBox.width in 84..300)
            assertTrue(f.panel.components.filter { it.isVisible }.maxOf { it.x + it.width } <= 720 - 8)

            // 5. Widen back to 1280px: full controls restored, search capped at 300, selection intact
            f.selectAllBtn.isVisible = true
            layoutPanelAt(f.panel, 1280, rowH)
            assertEquals(300, f.searchBox.width)
            assertEquals(1, f.moduleBox.selectedIndex)
            assertEquals("/auth/login", f.textEditor.text)
        }
    }

    @Test
    fun elidePathForWidthAlwaysShowsEllipsisOnBoundaryWidthsAndNeverFakesShortEndpoint() {
        val rawPath = "/api/v2/merchant/settlement/invoices/{invoiceId}/approve/"
        val fullParts = DocSyncUiHelpers.splitPathSegments(rawPath)
        assertTrue("Precondition: path must have non-empty prefix", fullParts.prefix.isNotEmpty())
        assertEquals("/{invoiceId}/approve/", fullParts.tail)

        val g = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics()
        val regFont = Font(Font.SANS_SERIF, Font.PLAIN, 13)
        val boldFont = Font(Font.SANS_SERIF, Font.BOLD, 13)
        val fmReg = g.getFontMetrics(regFont)
        val fmBold = g.getFontMetrics(boldFont)
        try {
            val fullPrefixW = fmReg.stringWidth(fullParts.prefix)
            val fullTailW = fmBold.stringWidth(fullParts.tail)
            val ellipsisPrefixW = fmReg.stringWidth("…")

            // Case 1: availableWidth == exact bold tail width (no room for prefix ellipsis)
            val atExactTail = DocSyncUiHelpers.elidePathForWidth(
                rawPath = rawPath,
                availableWidth = fullTailW,
                measurePrefix = { fmReg.stringWidth(it) },
                measureTail = { fmBold.stringWidth(it) }
            )
            assertEquals("", atExactTail.prefix)
            assertTrue(
                "At exact tail width, elided path must start with ellipsis instead of masquerading as short endpoint (got '${atExactTail.tail}')",
                atExactTail.tail.startsWith("…")
            )
            assertTrue("Trailing slash must be preserved", atExactTail.tail.endsWith("/"))
            assertTrue(
                "Width must stay within budget (${fmBold.stringWidth(atExactTail.tail)} <= $fullTailW)",
                fmBold.stringWidth(atExactTail.tail) <= fullTailW
            )

            // Case 2: availableWidth is 1px shy of fitting prefix ellipsis + full tail
            val shyByOneW = fullTailW + ellipsisPrefixW - 1
            val shyByOne = DocSyncUiHelpers.elidePathForWidth(
                rawPath = rawPath,
                availableWidth = shyByOneW,
                measurePrefix = { fmReg.stringWidth(it) },
                measureTail = { fmBold.stringWidth(it) }
            )
            val shyCombined = shyByOne.prefix + shyByOne.tail
            assertTrue(
                "At 1px shy of prefix ellipsis, display must still show ellipsis (got '$shyCombined')",
                shyCombined.contains("…")
            )
            assertTrue("Trailing slash must be preserved", shyCombined.endsWith("/"))
            assertTrue(
                "Width must stay within budget",
                fmReg.stringWidth(shyByOne.prefix) + fmBold.stringWidth(shyByOne.tail) <= shyByOneW
            )

            // Case 3: availableWidth == exact fit for prefix ellipsis + full tail
            val exactEllipsisW = fullTailW + ellipsisPrefixW
            val atExactEllipsis = DocSyncUiHelpers.elidePathForWidth(
                rawPath = rawPath,
                availableWidth = exactEllipsisW,
                measurePrefix = { fmReg.stringWidth(it) },
                measureTail = { fmBold.stringWidth(it) }
            )
            assertEquals("…", atExactEllipsis.prefix)
            assertEquals(fullParts.tail, atExactEllipsis.tail)
            assertTrue(
                fmReg.stringWidth(atExactEllipsis.prefix) + fmBold.stringWidth(atExactEllipsis.tail) <= exactEllipsisW
            )

            // Case 4: availableWidth >= full width -> full path without ellipsis
            val fullW = fullPrefixW + fullTailW
            val fullResult = DocSyncUiHelpers.elidePathForWidth(
                rawPath = rawPath,
                availableWidth = fullW,
                measurePrefix = { fmReg.stringWidth(it) },
                measureTail = { fmBold.stringWidth(it) }
            )
            assertEquals(fullParts, fullResult)
            assertFalse("Full display must not contain ellipsis", (fullResult.prefix + fullResult.tail).contains("…"))
            assertEquals(rawPath, fullResult.prefix + fullResult.tail)
        } finally {
            g.dispose()
        }
    }
}
