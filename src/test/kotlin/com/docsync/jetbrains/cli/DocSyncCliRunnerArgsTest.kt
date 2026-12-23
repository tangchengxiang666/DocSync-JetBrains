package com.docsync.jetbrains.cli

import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.PlatformTokens
import com.docsync.jetbrains.settings.ResolvedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DocSyncCliRunnerArgsTest {

    @Test
    fun buildsPostmanCheckAndPatchArgsWithoutPlaintextTokenInArgs() {
        val state = DocSyncSettings.State(
            srcDir = "/repo/src",
            docSourceType = "postman",
            postmanCollection = "12345-uid",
            postmanBaseUrl = "https://api.getpostman.com",
            postmanTargetFolder = "Order/V2"
        )
        val tokens = PlatformTokens(postmanApiKey = "PMAK-super-secret")

        val checkSpec = DocSyncCliRunner.buildCheckCommandSpec(
            state = state,
            tokens = tokens,
            projectBasePath = "/repo",
            jsonFormat = true,
            noCache = true
        )
        assertTrue(checkSpec.args.containsAll(listOf("--postman-collection", "12345-uid", "--postman-base-url", "https://api.getpostman.com", "--no-cache")))
        assertFalse(checkSpec.args.any { it.contains("PMAK-super-secret") })
        assertEquals("PMAK-super-secret", checkSpec.env["POSTMAN_API_KEY"])

        val patchSpec = DocSyncCliRunner.buildPatchCommandSpec(
            state = state,
            tokens = tokens,
            projectBasePath = "/repo",
            endpointFilters = listOf("POST /api/orders"),
            syncTarget = true,
            dryRun = true
        )
        assertTrue(patchSpec.args.contains("--sync-postman"))
        assertTrue(patchSpec.args.contains("--dry-run"))
        assertTrue(patchSpec.args.containsAll(listOf("--target-folder-path", "Order/V2")))
        assertFalse(patchSpec.args.any { it.contains("PMAK-super-secret") })
    }

    @Test
    fun buildsYapiArgsWithModuleMappingOverrides() {
        val state = DocSyncSettings.State(
            srcDir = "/repo/src",
            docSourceType = "yapi",
            yapiUrl = "https://yapi.company.com",
            yapiProjectId = "10",
            yapiCat = "默认分类",
            yapiMerge = "merge"
        )
        val target = ResolvedTarget(
            srcDir = "/repo/order-service",
            apifoxModuleId = "42",
            apifoxTargetFolderId = "订单服务",
            matchedRule = "order-service"
        )
        val tokens = PlatformTokens(yapiToken = "yapi-secret-token")

        val patchSpec = DocSyncCliRunner.buildPatchCommandSpec(
            state = state,
            tokens = tokens,
            projectBasePath = "/repo",
            target = target,
            syncTarget = true
        )
        assertTrue(patchSpec.args.containsAll(listOf("--yapi-url", "https://yapi.company.com")))
        assertTrue(patchSpec.args.containsAll(listOf("--yapi-project", "42")))
        assertTrue(patchSpec.args.containsAll(listOf("--yapi-cat", "订单服务")))
        assertTrue(patchSpec.args.contains("--sync-yapi"))
        assertTrue(patchSpec.args.containsAll(listOf("--yapi-merge", "merge")))
        assertFalse(patchSpec.args.any { it.contains("yapi-secret-token") })
        assertEquals("yapi-secret-token", patchSpec.env["YAPI_TOKEN"])
    }

    @Test
    fun buildsApipostArgsAndEnvSafely() {
        val state = DocSyncSettings.State(
            srcDir = "/repo/src",
            docSourceType = "apipost",
            apipostProjectId = "ap-7788",
            apipostUrl = "https://open.apipost.net",
            apipostTargetFolder = "用户中心",
            apipostOverwriteBehavior = "AUTO_MERGE"
        )
        val tokens = PlatformTokens(apipostToken = "ap-secret-token")

        val patchSpec = DocSyncCliRunner.buildPatchCommandSpec(
            state = state,
            tokens = tokens,
            projectBasePath = "/repo",
            syncTarget = true
        )
        assertTrue(patchSpec.args.containsAll(listOf("--apipost-project", "ap-7788")))
        assertTrue(patchSpec.args.containsAll(listOf("--apipost-url", "https://open.apipost.net")))
        assertTrue(patchSpec.args.contains("--sync-apipost"))
        assertTrue(patchSpec.args.containsAll(listOf("--target-folder-path", "用户中心")))
        assertTrue(patchSpec.args.containsAll(listOf("--apipost-overwrite", "AUTO_MERGE")))
        assertFalse(patchSpec.args.any { it.contains("ap-secret-token") })
        assertEquals("ap-secret-token", patchSpec.env["APIPOST_TOKEN"])
    }

    @Test
    fun buildsSpecApplyAndConfigAutoSyncArgs() {
        val specState = DocSyncSettings.State(
            srcDir = "/repo/src",
            docSourceType = "spec",
            specPath = "openapi.yaml"
        )
        val specPatch = DocSyncCliRunner.buildPatchCommandSpec(
            state = specState,
            tokens = PlatformTokens(),
            projectBasePath = "/repo",
            syncTarget = true
        )
        assertTrue(specPatch.args.containsAll(listOf("--spec", "openapi.yaml")))
        assertTrue(specPatch.args.contains("--apply"))
        assertFalse(specPatch.args.contains("--sync-apifox"))

        val configState = DocSyncSettings.State(
            srcDir = "/repo/src",
            docSourceType = "config"
        )
        val configPatch = DocSyncCliRunner.buildPatchCommandSpec(
            state = configState,
            tokens = PlatformTokens(yapiToken = "t-yapi"),
            projectBasePath = "/repo",
            syncTarget = true
        )
        assertTrue(configPatch.args.contains("--sync"))
        assertEquals("t-yapi", configPatch.env["YAPI_TOKEN"])
    }

    @Test
    fun detectsOutdatedCliFlagsForNewPlatformsAndRedactsSecrets() {
        val newFlags = listOf(
            "--postman-collection",
            "--sync-postman",
            "--yapi-url",
            "--sync-yapi",
            "--apipost-project",
            "--sync-apipost",
            "--sync"
        )
        for (flag in newFlags) {
            val res = CliResult(2, "", "Error: unknown flag: $flag")
            assertTrue("Expected outdated flag detection for $flag", DocSyncCliRunner.isOutdatedCliFlagError(res))
        }

        val tokens = PlatformTokens(
            apifoxToken = "APS-1111",
            postmanApiKey = "PMAK-2222",
            yapiToken = "YAPI+3333/abc=def",
            apipostToken = "APIP-4444"
        )
        val redacted = DocSyncCliRunner.redactSecrets(
            "failed GET https://yapi.local/api?token=YAPI%2B3333%2Fabc%3Ddef&raw=YAPI+3333/abc=def key=PMAK-2222",
            tokens
        )
        assertFalse(redacted.contains("YAPI+3333/abc=def"))
        assertFalse(redacted.contains("YAPI%2B3333%2Fabc%3Ddef"))
        assertFalse(redacted.contains("PMAK-2222"))
        assertTrue(redacted.contains("[REDACTED]"))
    }

    @Test
    fun implicitBlankStateWithDocsyncrcUsesGenericSyncAndNeverLeaksOldApifoxSettings() {
        val tmpDir = java.nio.file.Files.createTempDirectory("docsync-runner-rc-").toFile()
        try {
            java.io.File(tmpDir, ".docsyncrc.yaml").writeText("yapi_url: https://yapi.internal\n")
            val blankState = DocSyncSettings.State()
            val patchSpec = DocSyncCliRunner.buildPatchCommandSpec(
                state = blankState,
                tokens = PlatformTokens(yapiToken = "tok-1"),
                projectBasePath = tmpDir.absolutePath,
                syncTarget = true
            )
            assertTrue(patchSpec.args.contains("--sync"))
            assertFalse(patchSpec.args.contains("--sync-apifox"))

            // Old apifox defaults must not pollute Postman sync when resolveTarget returns blank overrides
            val postmanState = DocSyncSettings.State(
                srcDir = "/repo/src",
                docSourceType = "postman",
                apifoxModuleId = "999",
                apifoxTargetFolderId = "OldApifoxFolder",
                postmanCollection = "col.json",
                postmanTargetFolder = "PostmanFolder"
            )
            val resolvedTarget = DocSyncSettings.resolveTarget(postmanState, "svc", "svc/Ctrl.java")
            val postmanPatch = DocSyncCliRunner.buildPatchCommandSpec(
                state = postmanState,
                tokens = PlatformTokens(),
                projectBasePath = "/repo",
                target = resolvedTarget,
                syncTarget = true
            )
            assertTrue(postmanPatch.args.contains("--sync-postman"))
            assertTrue(postmanPatch.args.containsAll(listOf("--target-folder-path", "PostmanFolder")))
            assertFalse(postmanPatch.args.contains("OldApifoxFolder"))

            // Non-numeric apifoxModuleId is defensively ignored
            val apifoxState = DocSyncSettings.State(
                srcDir = "/repo/src",
                docSourceType = "apifox",
                apifoxProjectId = "123",
                apifoxModuleId = "not-a-number"
            )
            val apifoxCheck = DocSyncCliRunner.buildCheckCommandSpec(
                state = apifoxState,
                tokens = PlatformTokens(apifoxToken = "t"),
                projectBasePath = "/repo"
            )
            assertFalse(apifoxCheck.args.contains("--apifox-module"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }
}
