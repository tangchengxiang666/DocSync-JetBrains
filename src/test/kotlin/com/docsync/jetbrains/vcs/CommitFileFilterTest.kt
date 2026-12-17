package com.docsync.jetbrains.vcs

import com.docsync.jetbrains.settings.DocSyncSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class CommitFileFilterTest {

    @Test
    fun acceptsSupportedBackendLanguagesAndRejectsNonBackendFiles() {
        val accepted = listOf(
            "src/main/java/com/example/OrderController.java",
            "src/main/kotlin/com/example/UserController.kt",
            "internal/api/router.go",
            "app/routers/orders.py",
            "src/orders/orders.controller.ts",
            "routes/orders.js",
            "routes/orders.mjs",
            "routes/orders.cjs",
            "Controllers/OrdersController.cs"
        )
        for (p in accepted) {
            assertTrue("Expected accepted: $p", CommitFileFilter.isCandidateBackendPath(p))
        }

        val rejected = listOf(
            "README.md",
            "frontend/styles.css",
            "pom.xml",
            "package.json",
            "src/types/api.d.ts",
            "docs/openapi.yaml"
        )
        for (p in rejected) {
            assertFalse("Expected rejected: $p", CommitFileFilter.isCandidateBackendPath(p))
        }
    }

    @Test
    fun excludesTestDirectoriesTestFilesAndBuildOutputs() {
        val excluded = listOf(
            "src/test/java/com/example/OrderController.java",
            "src/main/java/com/example/OrderControllerTest.java",
            "src/main/java/com/example/OrderControllerTests.java",
            "src/main/kotlin/com/example/UserControllerTest.kt",
            "internal/api/router_test.go",
            "tests/test_orders.py",
            "app/test_orders.py",
            "app/orders_test.py",
            "src/orders/orders.controller.spec.ts",
            "src/orders/orders.controller.test.js",
            "Controllers/OrdersControllerTests.cs",
            "node_modules/express/index.js",
            "vendor/github.com/gin-gonic/gin/gin.go",
            "build/generated/OrderController.java",
            "target/generated-sources/OrderController.java"
        )
        for (p in excluded) {
            assertFalse("Expected excluded: $p", CommitFileFilter.isCandidateBackendPath(p))
        }
    }

    @Test
    fun filtersDeletedFilesAndRespectsProjectRelativePath() {
        // Put the temp project under a parent folder named "test" to ensure
        // relative path matching does not falsely exclude real source files.
        val outer = Files.createTempDirectory("docsync-commit-filter-").toFile()
        try {
            val projectRoot = File(outer, "test/my-service").apply { mkdirs() }
            val realController = File(projectRoot, "src/main/java/OrderController.java").apply {
                parentFile.mkdirs()
                writeText("class OrderController {}", StandardCharsets.UTF_8)
            }
            val unitTest = File(projectRoot, "src/test/java/OrderControllerTest.java").apply {
                parentFile.mkdirs()
                writeText("class OrderControllerTest {}", StandardCharsets.UTF_8)
            }
            val deletedController = File(projectRoot, "src/main/java/DeletedController.java")

            val filtered = CommitFileFilter.filterCandidateFiles(
                listOf(realController, realController, unitTest, deletedController, null),
                projectRoot.absolutePath
            )
            assertEquals(listOf(realController), filtered)
        } finally {
            outer.deleteRecursively()
        }
    }

    @Test
    fun evaluatesDocSourceConfiguredAccurately() {
        val tmpDir = Files.createTempDirectory("docsync-settings-check-").toFile()
        try {
            // 1. Completely empty state & no rc file -> false
            assertFalse(
                DocSyncSettings.isDocSourceConfigured(
                    DocSyncSettings.State(),
                    apifoxToken = "",
                    projectBasePath = tmpDir.absolutePath
                )
            )

            // 2. Apifox project ID without token -> false; with token -> true
            val apifoxState = DocSyncSettings.State(docSourceType = "apifox", apifoxProjectId = "123456")
            assertFalse(DocSyncSettings.isDocSourceConfigured(apifoxState, "", tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isDocSourceConfigured(apifoxState, "APS-token", tmpDir.absolutePath))

            // 3. Local spec file -> true only when file exists
            val specState = DocSyncSettings.State(docSourceType = "spec", specPath = "openapi.yaml")
            assertFalse(DocSyncSettings.isDocSourceConfigured(specState, "", tmpDir.absolutePath))
            File(tmpDir, "openapi.yaml").writeText("openapi: 3.0.3\n", StandardCharsets.UTF_8)
            assertTrue(DocSyncSettings.isDocSourceConfigured(specState, "", tmpDir.absolutePath))

            // 4. Remote spec URL -> true
            val urlState = DocSyncSettings.State(docSourceType = "spec_url", specUrl = "http://localhost:8080/v3/api-docs")
            assertTrue(DocSyncSettings.isDocSourceConfigured(urlState, "", tmpDir.absolutePath))

            // 5. .docsyncrc.yaml fallback (ignores commented-out lines)
            val rcFile = File(tmpDir, ".docsyncrc.yaml")
            rcFile.writeText("# spec: openapi.yaml\n# apifox_project: 999\n", StandardCharsets.UTF_8)
            assertFalse(DocSyncSettings.isDocSourceConfigured(DocSyncSettings.State(), "", tmpDir.absolutePath))

            rcFile.writeText("apifox_project: \"999\"\n", StandardCharsets.UTF_8)
            assertFalse(DocSyncSettings.isDocSourceConfigured(DocSyncSettings.State(), "", tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isDocSourceConfigured(DocSyncSettings.State(), "APS-token", tmpDir.absolutePath))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
