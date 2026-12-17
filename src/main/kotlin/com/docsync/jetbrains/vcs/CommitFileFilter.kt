package com.docsync.jetbrains.vcs

import com.intellij.openapi.vcs.CheckinProjectPanel
import java.io.File

/**
 * Filters pending VCS commit files down to existing backend source files
 * supported by DocSync CLI parsers, excluding deleted files, test files, and build outputs.
 */
object CommitFileFilter {

    private val SUPPORTED_EXTENSIONS = setOf(
        "java", "kt", "go", "py", "ts", "js", "mjs", "cjs", "cs"
    )

    private val EXCLUDED_DIR_SEGMENTS = setOf(
        "test", "tests", "__tests__", "spec",
        "node_modules", "vendor", "build", "target", "dist", "out",
        ".git", ".idea", "bin", "obj"
    )

    fun collectCandidateBackendFiles(panel: CheckinProjectPanel): List<File> {
        val basePath = panel.project.basePath
        val files = panel.selectedChanges.mapNotNull { change ->
            // Skip deleted files (afterRevision == null) so CLI --file never receives non-existent paths
            change.afterRevision?.file?.ioFile
        }
        return filterCandidateFiles(files, basePath)
    }

    fun filterCandidateFiles(files: Collection<File?>, projectBasePath: String? = null): List<File> {
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<File>()
        for (file in files) {
            if (file == null || !file.isFile) continue
            val normAbs = file.normalize().path.replace('\\', '/')
            if (!seen.add(normAbs.lowercase())) continue
            val relOrAbs = toRelativeOrNormalized(normAbs, projectBasePath)
            if (isCandidateBackendPath(relOrAbs)) {
                result.add(file)
            }
        }
        return result
    }

    fun isCandidateBackendPath(path: String): Boolean {
        val norm = path.replace('\\', '/').trim().trimStart('/')
        if (norm.isEmpty()) return false

        val fileName = norm.substringAfterLast('/')
        if (fileName.isEmpty()) return false
        val lowerName = fileName.lowercase()

        // Exclude TypeScript declaration files
        if (lowerName.endsWith(".d.ts")) return false

        val ext = lowerName.substringAfterLast('.', "")
        if (ext !in SUPPORTED_EXTENSIONS) return false

        // Exclude known test / build / vendor directories
        val segments = norm.split('/')
        if (segments.size > 1) {
            val dirSegments = segments.subList(0, segments.size - 1)
            for (seg in dirSegments) {
                if (seg.lowercase() in EXCLUDED_DIR_SEGMENTS) {
                    return false
                }
            }
        }

        // Exclude unit test filenames across supported languages
        if (isTestFileName(fileName, lowerName)) return false

        return true
    }

    private fun isTestFileName(fileName: String, lowerName: String): Boolean {
        return when {
            lowerName.endsWith("_test.go") -> true
            fileName.endsWith("Test.java") || fileName.endsWith("Tests.java") || fileName.endsWith("IT.java") -> true
            fileName.endsWith("Test.kt") || fileName.endsWith("Tests.kt") -> true
            fileName.endsWith("Test.cs") || fileName.endsWith("Tests.cs") -> true
            lowerName.startsWith("test_") && lowerName.endsWith(".py") -> true
            lowerName.endsWith("_test.py") -> true
            lowerName.endsWith(".spec.ts") || lowerName.endsWith(".test.ts") -> true
            lowerName.endsWith(".spec.js") || lowerName.endsWith(".test.js") -> true
            lowerName.endsWith(".spec.mjs") || lowerName.endsWith(".test.mjs") -> true
            lowerName.endsWith(".spec.cjs") || lowerName.endsWith(".test.cjs") -> true
            else -> false
        }
    }

    private fun toRelativeOrNormalized(normAbsPath: String, projectBasePath: String?): String {
        if (projectBasePath.isNullOrBlank()) return normAbsPath
        val normBase = File(projectBasePath).normalize().path.replace('\\', '/').trimEnd('/')
        if (normAbsPath.startsWith("$normBase/", ignoreCase = true)) {
            return normAbsPath.substring(normBase.length + 1)
        }
        return normAbsPath
    }
}
