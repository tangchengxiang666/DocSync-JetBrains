package com.docsync.jetbrains.ui

import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.LayoutManager
import javax.swing.AbstractButton
import javax.swing.JComboBox
import javax.swing.JComponent
import javax.swing.JLabel
import javax.swing.JPanel

/**
 * Custom single-row layout for the DocSync tool window filter bar.
 *
 * - Caps the search field strictly at [maxSearchWidthProvider] (default 300 logical px) so wide
 *   windows keep filter chips adjacent to the search field with extra space at the trailing edge.
 * - Continuously shrinks the search field down to [minSearchWidthProvider] (default 84 logical px)
 *   as available width narrows, avoiding GridBagLayout's abrupt collapse to minimumSize.
 * - Harmonizes the search field height with natural standard filter button height and vertically
 *   centers every control without forcing a cramped 24px height.
 * - Gracefully compresses shrinkable controls and gaps in ultra-narrow sidebars so no visible
 *   control overflows past the right edge.
 *
 * @author tangchengxiang
 */
class FilterBarLayout(
    private val searchComponent: Component,
    private val maxSearchWidthProvider: () -> Int = { JBUI.scale(300) },
    private val minSearchWidthProvider: () -> Int = { JBUI.scale(84) },
    private val gapProvider: () -> Int = { JBUI.scale(4) },
    private val minGapProvider: () -> Int = { JBUI.scale(2) },
    private val extremeMinSearchWidthProvider: () -> Int = { JBUI.scale(56) }
) : LayoutManager {

    override fun addLayoutComponent(name: String?, comp: Component?) = Unit

    override fun removeLayoutComponent(comp: Component?) = Unit

    override fun preferredLayoutSize(parent: Container): Dimension {
        synchronized(parent.treeLock) {
            val insets = parent.insets
            val visible = parent.components.filter { it.isVisible }
            if (visible.isEmpty()) {
                return Dimension(insets.left + insets.right, insets.top + insets.bottom)
            }
            val gap = gapProvider().coerceAtLeast(0)
            val maxSearchW = maxSearchWidthProvider().coerceAtLeast(1)
            val searchTargetH = computeSearchTargetHeight(visible)

            var totalW = insets.left + insets.right
            var maxH = 0
            for ((index, comp) in visible.withIndex()) {
                if (index > 0) totalW += gap
                val pref = comp.preferredSize
                if (comp === searchComponent) {
                    totalW += maxSearchW
                    maxH = maxOf(maxH, searchTargetH)
                } else {
                    totalW += pref.width.coerceAtLeast(0)
                    maxH = maxOf(maxH, pref.height.coerceAtLeast(0))
                }
            }
            return Dimension(totalW, insets.top + insets.bottom + maxH)
        }
    }

    override fun minimumLayoutSize(parent: Container): Dimension {
        synchronized(parent.treeLock) {
            val insets = parent.insets
            val visible = parent.components.filter { it.isVisible }
            if (visible.isEmpty()) {
                return Dimension(insets.left + insets.right, insets.top + insets.bottom)
            }
            val minGap = minGapProvider().coerceAtLeast(0)
            val minSearchW = minSearchWidthProvider().coerceIn(1, maxSearchWidthProvider().coerceAtLeast(1))
            val searchTargetH = computeSearchTargetHeight(visible)

            var totalW = insets.left + insets.right
            var maxH = 0
            for ((index, comp) in visible.withIndex()) {
                if (index > 0) totalW += minGap
                val pref = comp.preferredSize
                val min = comp.minimumSize
                if (comp === searchComponent) {
                    totalW += minSearchW
                    maxH = maxOf(maxH, searchTargetH)
                } else {
                    totalW += min.width.coerceIn(0, pref.width.coerceAtLeast(0))
                    maxH = maxOf(maxH, pref.height.coerceAtLeast(0))
                }
            }
            return Dimension(totalW, insets.top + insets.bottom + maxH)
        }
    }

    override fun layoutContainer(parent: Container) {
        synchronized(parent.treeLock) {
            val insets = parent.insets
            val visible = parent.components.filter { it.isVisible }
            if (visible.isEmpty()) return

            val availW = (parent.width - insets.left - insets.right).coerceAtLeast(0)
            val availH = (parent.height - insets.top - insets.bottom).coerceAtLeast(0)
            val gap = gapProvider().coerceAtLeast(0)
            val minGap = minGapProvider().coerceIn(0, gap)
            val maxSearchW = maxSearchWidthProvider().coerceAtLeast(1)
            val minSearchW = minSearchWidthProvider().coerceIn(1, maxSearchW)
            val extremeMinSearchW = extremeMinSearchWidthProvider().coerceIn(1, minSearchW)

            val searchIndex = visible.indexOfFirst { it === searchComponent }
            val hasSearch = searchIndex >= 0
            val gapCount = (visible.size - 1).coerceAtLeast(0)
            val others = visible.filter { it !== searchComponent }
            val prefWidths = others.map { it.preferredSize.width.coerceAtLeast(0) }
            val minWidths = others.mapIndexed { i, c -> c.minimumSize.width.coerceIn(0, prefWidths[i]) }
            val othersPrefW = prefWidths.sum()
            val othersMinW = minWidths.sum()

            var usedGap = gap
            var searchW = 0
            val otherWidths = IntArray(others.size)

            if (!hasSearch) {
                val totalNeeded = othersPrefW + gap * gapCount
                if (totalNeeded <= availW) {
                    prefWidths.forEachIndexed { i, w -> otherWidths[i] = w }
                } else {
                    usedGap = if (othersMinW + gap * gapCount <= availW) gap else minGap
                    val budget = (availW - usedGap * gapCount).coerceAtLeast(0)
                    allocateWidthsBetweenMinAndPref(budget, minWidths, prefWidths, otherWidths)
                }
            } else {
                val fullPrefWithNormalGap = maxSearchW + othersPrefW + gap * gapCount
                val minSearchWithPrefOthers = minSearchW + othersPrefW + gap * gapCount
                val minSearchWithMinOthersMinGap = minSearchW + othersMinW + minGap * gapCount

                when {
                    availW >= fullPrefWithNormalGap -> {
                        // Wide window: cap search at maxSearchW, place filters adjacent, leave trailing whitespace.
                        searchW = maxSearchW
                        prefWidths.forEachIndexed { i, w -> otherWidths[i] = w }
                        usedGap = gap
                    }
                    availW >= minSearchWithPrefOthers -> {
                        // Smooth continuous shrink of search field from maxSearchW down to minSearchW.
                        searchW = availW - othersPrefW - gap * gapCount
                        prefWidths.forEachIndexed { i, w -> otherWidths[i] = w }
                        usedGap = gap
                    }
                    availW >= minSearchWithMinOthersMinGap -> {
                        // Keep search at minSearchW and shrink shrinkable controls (e.g. module combo) smoothly.
                        usedGap = if (availW >= minSearchW + othersMinW + gap * gapCount) {
                            gap
                        } else if (gapCount > 0) {
                            ((availW - minSearchW - othersMinW) / gapCount).coerceIn(minGap, gap)
                        } else {
                            0
                        }
                        searchW = minSearchW
                        val othersBudget = (availW - searchW - usedGap * gapCount).coerceAtLeast(othersMinW)
                        allocateWidthsBetweenMinAndPref(othersBudget, minWidths, prefWidths, otherWidths)
                    }
                    else -> {
                        // Extreme narrow sidebar: tighten gap and prioritize keeping search usable (>= minSearchW)
                        // while fitting all visible controls without overflow or overlap.
                        usedGap = if (gapCount > 0 && availW < minGap * gapCount) {
                            availW / gapCount
                        } else {
                            minGap
                        }
                        val contentBudget = (availW - usedGap * gapCount).coerceAtLeast(0)
                        val minOthersFloor = others.size * (minSearchW / 5).coerceAtLeast(12)
                        if (others.isEmpty()) {
                            searchW = contentBudget.coerceAtMost(maxSearchW)
                        } else if (contentBudget >= minSearchW + minOthersFloor) {
                            searchW = minSearchW
                            val othersBudget = (contentBudget - searchW).coerceAtLeast(0)
                            val scaledOthers = scaleProportionally(
                                othersBudget,
                                IntArray(others.size) { minWidths[it].coerceAtLeast(1) }
                            )
                            scaledOthers.copyInto(otherWidths)
                        } else if (contentBudget >= extremeMinSearchW + othersMinW) {
                            searchW = contentBudget - othersMinW
                            minWidths.forEachIndexed { i, w -> otherWidths[i] = w }
                        } else {
                            val targets = IntArray(others.size + 1)
                            targets[0] = extremeMinSearchW
                            for (i in others.indices) {
                                targets[i + 1] = minWidths[i].coerceAtLeast(1)
                            }
                            val scaled = scaleProportionally(contentBudget, targets)
                            searchW = scaled[0]
                            for (i in others.indices) {
                                otherWidths[i] = scaled[i + 1]
                            }
                        }
                    }
                }
            }

            val searchTargetH = computeSearchTargetHeight(visible)
            var x = insets.left
            var otherCursor = 0
            for (comp in visible) {
                val w = if (comp === searchComponent) searchW else otherWidths[otherCursor++]
                val naturalH = if (comp === searchComponent) searchTargetH else comp.preferredSize.height.coerceAtLeast(1)
                val h = if (availH > 0) naturalH.coerceAtMost(availH) else naturalH
                val y = insets.top + ((availH - h) / 2).coerceAtLeast(0)
                comp.setBounds(x, y, w.coerceAtLeast(0), h.coerceAtLeast(0))
                if (comp === searchComponent && comp is Container) {
                    comp.doLayout()
                }
                x += w + usedGap
            }
        }
    }

    private fun computeSearchTargetHeight(visible: List<Component>): Int {
        val searchNaturalH = searchComponent.preferredSize.height.coerceAtLeast(1)
        val buttonHeights = visible
            .filter { it !== searchComponent && (it is AbstractButton || it is JComboBox<*>) }
            .map { it.preferredSize.height.coerceAtLeast(1) }
        val refButtonH = buttonHeights.maxOrNull() ?: 0
        return maxOf(searchNaturalH, refButtonH)
    }

    private fun allocateWidthsBetweenMinAndPref(
        budget: Int,
        minWidths: List<Int>,
        prefWidths: List<Int>,
        out: IntArray
    ) {
        if (out.isEmpty()) return
        val sumMin = minWidths.sum()
        if (budget <= sumMin) {
            val scaled = scaleProportionally(budget, IntArray(minWidths.size) { minWidths[it].coerceAtLeast(1) })
            scaled.copyInto(out)
            return
        }
        val extra = budget - sumMin
        val slacks = IntArray(minWidths.size) { (prefWidths[it] - minWidths[it]).coerceAtLeast(0) }
        val totalSlack = slacks.sum()
        if (totalSlack <= 0) {
            minWidths.forEachIndexed { i, w -> out[i] = w }
            return
        }
        var distributed = 0
        for (i in out.indices) {
            val add = if (extra >= totalSlack) {
                slacks[i]
            } else {
                ((extra.toLong() * slacks[i]) / totalSlack).toInt().coerceAtMost(slacks[i])
            }
            out[i] = minWidths[i] + add
            distributed += add
        }
        var remainder = (extra - distributed).coerceAtMost(totalSlack - distributed)
        var i = 0
        while (remainder > 0 && i < out.size) {
            if (out[i] < prefWidths[i]) {
                out[i]++
                remainder--
            }
            i++
        }
    }

    private fun scaleProportionally(budget: Int, weights: IntArray): IntArray {
        val result = IntArray(weights.size)
        if (budget <= 0 || weights.isEmpty()) return result
        val total = weights.sum().coerceAtLeast(1)
        var used = 0
        for (i in weights.indices) {
            val allocated = ((budget.toLong() * weights[i]) / total).toInt()
            result[i] = allocated
            used += allocated
        }
        var rem = budget - used
        var idx = 0
        while (rem > 0 && idx < result.size) {
            result[idx]++
            rem--
            idx++
        }
        return result
    }
}

/**
 * Detail header container that strictly left-aligns the HTTP method badge / path row
 * and the secondary metadata row while keeping the right-hand action buttons anchored
 * and allowing the text column to shrink cleanly with smart single-line path elision.
 *
 * @author tangchengxiang
 */
class DetailHeaderPanel(
    val methodBadge: JLabel,
    val pathComponent: JComponent,
    val metaLabel: JLabel,
    val rightButtons: JComponent,
    private val onPathAvailableWidthChanged: (Int) -> Unit = {}
) : JPanel(BorderLayout(JBUI.scale(6), 0)) {

    val titleRow: JPanel = object : JPanel(BorderLayout(0, 0)) {
        override fun getMinimumSize(): Dimension {
            val superMin = super.getMinimumSize()
            return Dimension(0, superMin.height)
        }
    }.apply {
        isOpaque = false
        add(methodBadge, BorderLayout.WEST)
        add(pathComponent, BorderLayout.CENTER)
    }

    val titleCol: JPanel = object : JPanel(BorderLayout(0, JBUI.scale(2))) {
        override fun getMinimumSize(): Dimension {
            val superMin = super.getMinimumSize()
            return Dimension(0, superMin.height)
        }
    }.apply {
        isOpaque = false
        add(titleRow, BorderLayout.NORTH)
        add(metaLabel, BorderLayout.SOUTH)
    }

    private var lastNotifiedPathWidth: Int = -1

    init {
        add(titleCol, BorderLayout.CENTER)
        add(rightButtons, BorderLayout.EAST)
    }

    override fun doLayout() {
        super.doLayout()
        titleCol.doLayout()
        titleRow.doLayout()
        val pathW = pathComponent.width
        if (pathW > 0 && pathW != lastNotifiedPathWidth) {
            lastNotifiedPathWidth = pathW
            onPathAvailableWidthChanged(pathW)
        }
    }

    fun resetCachedPathWidth() {
        lastNotifiedPathWidth = -1
    }
}
