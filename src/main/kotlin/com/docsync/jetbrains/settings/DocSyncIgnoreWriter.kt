package com.docsync.jetbrains.settings

import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import java.io.File
import java.nio.charset.StandardCharsets

object DocSyncIgnoreWriter {

    fun addIgnoredEndpoint(project: Project, endpointKey: String): Pair<Boolean, String> {
        return appendRuleItem(project, "ignore_endpoints", endpointKey.trim())
    }

    fun addIgnoredField(project: Project, fieldPattern: String): Pair<Boolean, String> {
        return appendRuleItem(project, "ignore_fields", fieldPattern.trim())
    }

    private fun appendRuleItem(project: Project, listKey: String, value: String): Pair<Boolean, String> {
        val base = project.basePath ?: return false to "无法获取项目根目录"
        if (value.isBlank()) return false to "规则内容为空"

        val yamlFile = listOf(File(base, ".docsyncrc.yaml"), File(base, ".docsyncrc.yml"))
            .firstOrNull { it.isFile } ?: File(base, ".docsyncrc.yaml")

        val quoted = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        val lines = if (yamlFile.isFile) {
            yamlFile.readLines(StandardCharsets.UTF_8).toMutableList()
        } else {
            mutableListOf(
                "# DocSync configuration",
                "parser: auto",
                "rules:",
                "  ignore_endpoints: []",
                "  ignore_fields: []"
            )
        }

        // Check if already present
        if (lines.any { it.trim() == "- $quoted" || it.trim() == "- $value" }) {
            return true to "该规则已存在于 ${yamlFile.name}"
        }

        val updated = insertIntoYamlList(lines, listKey, quoted)
        yamlFile.writeText(updated.joinToString("\n") + "\n", StandardCharsets.UTF_8)
        LocalFileSystem.getInstance().refreshAndFindFileByIoFile(yamlFile)?.refresh(true, false)
        return true to "已写入 ${yamlFile.name} ($listKey: $quoted)"
    }

    private fun insertIntoYamlList(lines: MutableList<String>, listKey: String, quotedValue: String): List<String> {
        // 1. Find existing `rules:` block
        var rulesIdx = lines.indexOfFirst { it.trimStart().startsWith("rules:") && !it.trimStart().startsWith("#") }
        if (rulesIdx < 0) {
            if (lines.isNotEmpty() && lines.last().isNotBlank()) lines.add("")
            lines.add("rules:")
            lines.add("  $listKey:")
            lines.add("    - $quotedValue")
            return lines
        }

        // 2. Search for `listKey:` inside `rules:` block
        val rulesIndent = indentOf(lines[rulesIdx])
        var keyIdx = -1
        var rulesEndIdx = lines.size
        for (i in (rulesIdx + 1) until lines.size) {
            val trimmed = lines[i].trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val ind = indentOf(lines[i])
            if (ind <= rulesIndent) {
                rulesEndIdx = i
                break
            }
            if (trimmed.startsWith("$listKey:")) {
                keyIdx = i
                break
            }
        }

        if (keyIdx < 0) {
            val keyIndent = " ".repeat(rulesIndent + 2)
            val itemIndent = " ".repeat(rulesIndent + 4)
            lines.add(rulesEndIdx, "$itemIndent- $quotedValue")
            lines.add(rulesEndIdx, "$keyIndent$listKey:")
            return lines
        }

        val keyLine = lines[keyIdx]
        val keyIndent = indentOf(keyLine)
        val itemIndent = " ".repeat(keyIndent + 2)
        val afterColon = keyLine.substringAfter("$listKey:").trim()

        // Handle inline empty array `ignore_endpoints: []`
        if (afterColon == "[]" || afterColon.startsWith("[] #") || afterColon.startsWith("[]#")) {
            lines[keyIdx] = " ".repeat(keyIndent) + "$listKey:"
            lines.add(keyIdx + 1, "$itemIndent- $quotedValue")
            return lines
        }

        // Handle inline non-empty array `ignore_fields: ["a", "b"]`
        if (afterColon.startsWith("[") && afterColon.contains("]")) {
            val inner = afterColon.substringAfter("[").substringBeforeLast("]").trim()
            val items = inner.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            lines[keyIdx] = " ".repeat(keyIndent) + "$listKey:"
            var insertPos = keyIdx + 1
            for (it in items) {
                lines.add(insertPos++, "$itemIndent- $it")
            }
            lines.add(insertPos, "$itemIndent- $quotedValue")
            return lines
        }

        // Block sequence: append at end of this list
        var insertAt = keyIdx + 1
        while (insertAt < lines.size) {
            val t = lines[insertAt].trim()
            if (t.isEmpty() || t.startsWith("#")) {
                insertAt++
                continue
            }
            if (indentOf(lines[insertAt]) > keyIndent || t.startsWith("- ")) {
                insertAt++
                continue
            }
            break
        }
        lines.add(insertAt, "$itemIndent- $quotedValue")
        return lines
    }

    private fun indentOf(line: String): Int = line.takeWhile { it == ' ' }.length
}
