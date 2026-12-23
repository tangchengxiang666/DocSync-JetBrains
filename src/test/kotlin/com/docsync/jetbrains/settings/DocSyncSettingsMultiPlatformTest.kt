package com.docsync.jetbrains.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class DocSyncSettingsMultiPlatformTest {

    @Test
    fun effectiveDocSourceTypeSupportsAllSevenPlatformsAndInfersFromFields() {
        assertEquals("apifox", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "apifox")))
        assertEquals("postman", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "postman")))
        assertEquals("yapi", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "yapi")))
        assertEquals("apipost", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "apipost")))
        assertEquals("spec", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "spec")))
        assertEquals("spec_url", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "spec_url")))
        assertEquals("config", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(docSourceType = "config")))

        // Implicit inference when docSourceType is empty
        assertEquals("postman", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(postmanCollection = "col.json")))
        assertEquals("yapi", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(yapiUrl = "https://yapi.local")))
        assertEquals("apipost", DocSyncSettings.effectiveDocSourceType(DocSyncSettings.State(apipostProjectId = "p-1")))
    }

    @Test
    fun postmanLocalFileWorksWithoutApiKeyWhileRemoteUidRequiresApiKey() {
        val tmpDir = Files.createTempDirectory("docsync-postman-test-").toFile()
        try {
            val localState = DocSyncSettings.State(
                docSourceType = "postman",
                postmanCollection = "docs/api.postman_collection.json"
            )
            // Missing local file -> not configured & not syncable
            assertFalse(DocSyncSettings.isDocSourceConfigured(localState, projectBasePath = tmpDir.absolutePath))
            assertFalse(DocSyncSettings.isSyncTargetConfigured(localState, projectBasePath = tmpDir.absolutePath))
            assertTrue(
                DocSyncSettings.syncDisabledReason(localState, projectBasePath = tmpDir.absolutePath)
                    .orEmpty()
                    .contains("不存在")
            )

            // Create local file -> configured & syncable without API key
            val colFile = File(tmpDir, "docs/api.postman_collection.json").apply {
                parentFile.mkdirs()
                writeText("""{"info":{"name":"Demo"},"item":[]}""", StandardCharsets.UTF_8)
            }
            assertTrue(colFile.isFile)
            assertTrue(DocSyncSettings.isDocSourceConfigured(localState, projectBasePath = tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isSyncTargetConfigured(localState, projectBasePath = tmpDir.absolutePath))
            assertNull(DocSyncSettings.syncDisabledReason(localState, projectBasePath = tmpDir.absolutePath))

            // Remote UID -> requires POSTMAN_API_KEY
            val remoteState = DocSyncSettings.State(
                docSourceType = "postman",
                postmanCollection = "12345678-abcd-efgh-ijkl-1234567890ab"
            )
            assertFalse(DocSyncSettings.isDocSourceConfigured(remoteState, projectBasePath = tmpDir.absolutePath))
            assertFalse(DocSyncSettings.isSyncTargetConfigured(remoteState, projectBasePath = tmpDir.absolutePath))
            assertTrue(
                DocSyncSettings.syncDisabledReason(remoteState, projectBasePath = tmpDir.absolutePath)
                    .orEmpty()
                    .contains("POSTMAN_API_KEY")
            )

            assertTrue(
                DocSyncSettings.isDocSourceConfigured(
                    remoteState,
                    projectBasePath = tmpDir.absolutePath,
                    postmanApiKey = "PMAK-secret"
                )
            )
            assertTrue(
                DocSyncSettings.isSyncTargetConfigured(
                    remoteState,
                    projectBasePath = tmpDir.absolutePath,
                    postmanApiKey = "PMAK-secret"
                )
            )
            assertNull(
                DocSyncSettings.syncDisabledReason(
                    remoteState,
                    projectBasePath = tmpDir.absolutePath,
                    postmanApiKey = "PMAK-secret"
                )
            )
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun yapiAndApipostRequireUrlOrProjectIdAndToken() {
        val yapiState = DocSyncSettings.State(docSourceType = "yapi", yapiUrl = "https://yapi.company.com")
        assertEquals("YApi", DocSyncSettings.activePlatformDisplayName(yapiState, null))
        assertFalse(DocSyncSettings.isDocSourceConfigured(yapiState))
        assertFalse(DocSyncSettings.isSyncTargetConfigured(yapiState))
        assertTrue(DocSyncSettings.isDocSourceConfigured(yapiState, yapiToken = "yapi-tok"))
        assertTrue(DocSyncSettings.isSyncTargetConfigured(yapiState, yapiToken = "yapi-tok"))
        assertNull(DocSyncSettings.syncDisabledReason(yapiState, yapiToken = "yapi-tok"))

        val apipostState = DocSyncSettings.State(docSourceType = "apipost", apipostProjectId = "proj-999")
        assertEquals("ApiPost", DocSyncSettings.activePlatformDisplayName(apipostState, null))
        assertFalse(DocSyncSettings.isDocSourceConfigured(apipostState))
        assertFalse(DocSyncSettings.isSyncTargetConfigured(apipostState))
        assertTrue(DocSyncSettings.isDocSourceConfigured(apipostState, apipostToken = "ap-tok"))
        assertTrue(DocSyncSettings.isSyncTargetConfigured(apipostState, apipostToken = "ap-tok"))
        assertNull(DocSyncSettings.syncDisabledReason(apipostState, apipostToken = "ap-tok"))
    }

    @Test
    fun specLocalIsSyncableAndSpecUrlIsReadOnly() {
        val tmpDir = Files.createTempDirectory("docsync-spec-test-").toFile()
        try {
            File(tmpDir, "openapi.yaml").writeText("openapi: 3.0.3\n", StandardCharsets.UTF_8)
            val specState = DocSyncSettings.State(docSourceType = "spec", specPath = "openapi.yaml")
            assertEquals("本地 OpenAPI", DocSyncSettings.activePlatformDisplayName(specState, tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isDocSourceConfigured(specState, projectBasePath = tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isSyncTargetConfigured(specState, projectBasePath = tmpDir.absolutePath))
            assertNull(DocSyncSettings.syncDisabledReason(specState, projectBasePath = tmpDir.absolutePath))

            val urlState = DocSyncSettings.State(docSourceType = "spec_url", specUrl = "https://api.example.com/v3/api-docs")
            assertEquals("远程 OpenAPI URL", DocSyncSettings.activePlatformDisplayName(urlState, tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isDocSourceConfigured(urlState, projectBasePath = tmpDir.absolutePath))
            assertFalse(DocSyncSettings.isSyncTargetConfigured(urlState, projectBasePath = tmpDir.absolutePath))
            val reason = DocSyncSettings.syncDisabledReason(urlState, projectBasePath = tmpDir.absolutePath)
            assertNotNull(reason)
            assertTrue(reason!!.contains("只读"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun configModeParsesNewPlatformsFromDocsyncrcYaml() {
        val tmpDir = Files.createTempDirectory("docsync-rc-multi-").toFile()
        try {
            val rcFile = File(tmpDir, ".docsyncrc.yaml")
            val cfgState = DocSyncSettings.State(docSourceType = "config")

            // 1. YApi in .docsyncrc.yaml
            rcFile.writeText("yapi_url: \"https://yapi.internal\"\nyapi_cat: \"订单\"\n", StandardCharsets.UTF_8)
            assertEquals("yapi", DocSyncSettings.activePlatformKey(cfgState, tmpDir.absolutePath))
            assertEquals("YApi", DocSyncSettings.activePlatformDisplayName(cfgState, tmpDir.absolutePath))
            assertFalse(DocSyncSettings.isSyncTargetConfigured(cfgState, projectBasePath = tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isSyncTargetConfigured(cfgState, projectBasePath = tmpDir.absolutePath, yapiToken = "t"))

            // 2. ApiPost in .docsyncrc.yaml
            rcFile.writeText("apipost_project: 'ap-100'\n", StandardCharsets.UTF_8)
            assertEquals("apipost", DocSyncSettings.activePlatformKey(cfgState, tmpDir.absolutePath))
            assertEquals("ApiPost", DocSyncSettings.activePlatformDisplayName(cfgState, tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isSyncTargetConfigured(cfgState, projectBasePath = tmpDir.absolutePath, apipostToken = "t"))

            // 3. Local Postman collection in .docsyncrc.yaml
            File(tmpDir, "collection.json").writeText("{}", StandardCharsets.UTF_8)
            rcFile.writeText("postman_collection: collection.json\n", StandardCharsets.UTF_8)
            assertEquals("postman", DocSyncSettings.activePlatformKey(cfgState, tmpDir.absolutePath))
            assertEquals("Postman", DocSyncSettings.activePlatformDisplayName(cfgState, tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isDocSourceConfigured(cfgState, projectBasePath = tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isSyncTargetConfigured(cfgState, projectBasePath = tmpDir.absolutePath))

            // 4. Read-only spec_url in .docsyncrc.yaml
            rcFile.writeText("spec_url: https://example.com/openapi.json\n", StandardCharsets.UTF_8)
            assertEquals("spec_url", DocSyncSettings.activePlatformKey(cfgState, tmpDir.absolutePath))
            assertTrue(DocSyncSettings.isDocSourceConfigured(cfgState, projectBasePath = tmpDir.absolutePath))
            assertFalse(DocSyncSettings.isSyncTargetConfigured(cfgState, projectBasePath = tmpDir.absolutePath))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun effectiveCliSourceTypeRoutesBlankStateWithRcFileToConfig() {
        val tmpDir = Files.createTempDirectory("docsync-cli-src-").toFile()
        try {
            val blankState = DocSyncSettings.State()
            // No rc file -> falls back to apifox
            assertEquals("apifox", DocSyncSettings.effectiveCliSourceType(blankState, tmpDir.absolutePath))

            // With .docsyncrc.yaml -> routes to config (--sync) instead of apifox (--sync-apifox)
            File(tmpDir, ".docsyncrc.yaml").writeText("yapi_url: https://yapi.local\n", StandardCharsets.UTF_8)
            assertEquals("config", DocSyncSettings.effectiveCliSourceType(blankState, tmpDir.absolutePath))

            // Explicit field set -> uses that platform
            val explicitYapi = DocSyncSettings.State(yapiUrl = "https://yapi.local")
            assertEquals("yapi", DocSyncSettings.effectiveCliSourceType(explicitYapi, tmpDir.absolutePath))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun resolveTargetDoesNotLeakOldApifoxDefaultsIntoOtherPlatforms() {
        val state = DocSyncSettings.State(
            srcDir = "/repo/src",
            docSourceType = "postman",
            apifoxModuleId = "999",
            apifoxTargetFolderId = "旧Apifox目录",
            postmanCollection = "docs/col.json",
            postmanTargetFolder = "Orders/V2",
            moduleMappings = mutableListOf(
                ModuleMapping(
                    moduleOrPath = "order-service",
                    apifoxModuleId = "",
                    apifoxTargetFolderId = "",
                    srcDirOverride = "/repo/order-service"
                ),
                ModuleMapping(
                    moduleOrPath = "user-service",
                    apifoxModuleId = "42",
                    apifoxTargetFolderId = "Users/V1",
                    srcDirOverride = ""
                )
            )
        )

        // Unmatched module: apifoxModuleId and apifoxTargetFolderId must stay blank
        val unmatched = DocSyncSettings.resolveTarget(state, "other-service", "other-service/Ctrl.java")
        assertEquals("", unmatched.apifoxModuleId)
        assertEquals("", unmatched.apifoxTargetFolderId)

        // Matched rule with blank overrides: must stay blank rather than inheriting s.apifox*
        val matchedBlank = DocSyncSettings.resolveTarget(state, "order-service", "order-service/OrderCtrl.java")
        assertEquals("/repo/order-service", matchedBlank.srcDir)
        assertEquals("", matchedBlank.apifoxModuleId)
        assertEquals("", matchedBlank.apifoxTargetFolderId)

        // Matched rule with explicit overrides: preserves explicit overrides
        val matchedExplicit = DocSyncSettings.resolveTarget(state, "user-service", "user-service/UserCtrl.java")
        assertEquals("42", matchedExplicit.apifoxModuleId)
        assertEquals("Users/V1", matchedExplicit.apifoxTargetFolderId)
    }
}
