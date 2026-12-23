package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DriftItem
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class DocSyncUiHelpersTest {

    @Test
    fun sanitizeDisplayUrlStripsCredentialsQueryFragmentAndHandlesMalformedOrUnderscoreHosts() {
        val raw = "https://admin:supersecret@api.example.com:8443/v3/api-docs?token=abc123&key=xyz#section"
        val sanitized = DocSyncUiHelpers.sanitizeDisplayUrl(raw)
        assertEquals("https://api.example.com:8443/v3/api-docs", sanitized)
        assertFalse(sanitized.contains("supersecret"))
        assertFalse(sanitized.contains("abc123"))
        assertFalse(sanitized.contains("section"))

        // Underscore internal hostname where java.net.URI.host is null
        val underscoreHost = "http://user:pw123@yapi_internal_svc:3000/api/open?token=secret999#frag"
        val sanitizedUnderscore = DocSyncUiHelpers.sanitizeDisplayUrl(underscoreHost)
        assertEquals("http://yapi_internal_svc:3000/api/open", sanitizedUnderscore)
        assertFalse(sanitizedUnderscore.contains("pw123"))
        assertFalse(sanitizedUnderscore.contains("secret999"))

        // Malformed URL with spaces/credentials must never echo raw sensitive string
        val malformed = "http://bad user:mysecret@host name/path?token=leak"
        val sanitizedMalformed = DocSyncUiHelpers.sanitizeDisplayUrl(malformed)
        assertEquals("<已脱敏 URL>", sanitizedMalformed)
        assertFalse(sanitizedMalformed.contains("mysecret"))
        assertFalse(sanitizedMalformed.contains("leak"))

        val noScheme = "secret_user:secret_pass@internal/path?api_key=12345"
        val sanitizedNoScheme = DocSyncUiHelpers.sanitizeDisplayUrl(noScheme)
        assertEquals("<已脱敏 URL>", sanitizedNoScheme)
        assertFalse(sanitizedNoScheme.contains("secret_pass"))
    }

    @Test
    fun describeTargetStatusCoversReadOnlyGroupedNumericIdsAndConfigModeWithoutLeakingManualFields() {
        val specUrlState = DocSyncSettings.State(
            docSourceType = "spec_url",
            specUrl = "https://docs.internal/v3/api-docs?api_key=secret-token",
            apifoxProjectId = "99999",
            apifoxModuleId = "12345"
        )
        val ro = DocSyncUiHelpers.describeTargetStatus(
            state = specUrlState,
            projectBasePath = null,
            isDocConfigured = true,
            isSyncConfigured = false,
            syncDisabledReason = "当前文档源为只读远程 OpenAPI URL"
        )
        assertEquals(TargetStatusLevel.READ_ONLY, ro.level)
        assertTrue(ro.badgeText.contains("只读"))
        assertFalse(ro.badgeText.contains("secret-token"))
        assertFalse(ro.badgeText.contains("99999"))
        assertFalse(ro.bannerSummary.contains("12345"))

        val apifoxState = DocSyncSettings.State(
            docSourceType = "apifox",
            apifoxProjectId = "10293",
            apifoxModuleId = "1001",
            apifoxTargetFolderId = "订单"
        )
        val grouped = DocSyncUiHelpers.describeTargetStatus(
            state = apifoxState,
            projectBasePath = null,
            isDocConfigured = true,
            isSyncConfigured = true,
            syncDisabledReason = null,
            groupedMode = true,
            groupedCount = 3
        )
        assertEquals(TargetStatusLevel.READY, grouped.level)
        assertTrue(grouped.badgeText.contains("10293"))
        assertTrue(grouped.badgeText.contains("3 模块"))

        // Valid numeric module ID overrides default
        val numericTarget = ResolvedTarget(
            srcDir = "services/order",
            apifoxModuleId = "8801",
            apifoxTargetFolderId = "订单中心",
            matchedRule = "order-service"
        )
        val routed = DocSyncUiHelpers.describeTargetStatus(
            state = apifoxState,
            projectBasePath = null,
            isDocConfigured = true,
            isSyncConfigured = true,
            syncDisabledReason = null,
            activeTarget = numericTarget
        )
        assertTrue(routed.badgeText.contains("8801"))
        assertTrue(routed.badgeText.contains("订单中心"))

        // Non-numeric module ID is ignored by CLI, so UI falls back to numeric state module ID
        val nonNumericTarget = ResolvedTarget(
            srcDir = "services/order",
            apifoxModuleId = "not-a-number",
            apifoxTargetFolderId = "订单中心",
            matchedRule = "order-service"
        )
        val fallbackLines = DocSyncUiHelpers.describeEffectiveTargetLines(apifoxState, null, nonNumericTarget)
        assertTrue(fallbackLines.any { it.contains("1001") })
        assertFalse(fallbackLines.any { it.contains("not-a-number") })

        // Config mode must NOT leak leftover manual fields or guessed overwrite strategies
        val tmpDir = Files.createTempDirectory("docsync-config-ui-test-").toFile()
        try {
            File(tmpDir, ".docsyncrc.yaml").writeText("apifox_project: 77777\n", StandardCharsets.UTF_8)
            val cfgState = DocSyncSettings.State(
                docSourceType = "config",
                apifoxProjectId = "11111",
                apifoxModuleId = "22222",
                apifoxTargetFolderId = "残留目录",
                apifoxOverwriteBehavior = "CREATE_NEW"
            )
            val cfgStatus = DocSyncUiHelpers.describeTargetStatus(
                state = cfgState,
                projectBasePath = tmpDir.absolutePath,
                isDocConfigured = true,
                isSyncConfigured = true,
                syncDisabledReason = null
            )
            assertTrue(cfgStatus.badgeText.contains("77777"))
            assertFalse(cfgStatus.badgeText.contains("11111"))
            assertFalse(cfgStatus.badgeText.contains("22222"))
            assertFalse(cfgStatus.badgeText.contains("残留目录"))
            assertFalse(cfgStatus.bannerSummary.contains("CREATE_NEW"))
            assertTrue(cfgStatus.bannerSummary.contains(".docsyncrc.yaml"))

            val cfgLines = DocSyncUiHelpers.describeEffectiveTargetLines(cfgState, tmpDir.absolutePath, null)
            assertTrue(cfgLines.any { it.contains("77777") })
            assertTrue(cfgLines.any { it.contains("由 .docsyncrc.yaml") })
            assertFalse(cfgLines.any { it.contains("11111") || it.contains("CREATE_NEW") || it.contains("残留目录") })
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun splitPathSegmentsHighlightsTailForLongPaths() {
        val longParts = DocSyncUiHelpers.splitPathSegments("/api/v2/merchant/settlement/invoices/{invoiceId}/approve")
        assertEquals("/api/v2/merchant/settlement/invoices", longParts.prefix)
        assertEquals("/{invoiceId}/approve", longParts.tail)

        val shortParts = DocSyncUiHelpers.splitPathSegments("/api/users")
        assertEquals("", shortParts.prefix)
        assertEquals("/api/users", shortParts.tail)
    }

    @Test
    fun formatFieldTransitionOnlyReturnsRealEvidence() {
        val typeItem = DriftItem("BREAKING", "type_changed", "request.amount", "type changed", oldType = "integer", newType = "string")
        assertEquals("integer → string", DocSyncUiHelpers.formatFieldTransition(typeItem, useChinese = true))

        val reqItem = DriftItem("BREAKING", "required_changed", "request.currency", "required changed: optional -> required")
        assertEquals("可选 → 必填", DocSyncUiHelpers.formatFieldTransition(reqItem, useChinese = true))

        val addedItem = DriftItem("WARNING", "added", "response.extra", "field missing in doc")
        assertNull(DocSyncUiHelpers.formatFieldTransition(addedItem, useChinese = true))

        val emptyTypeItem = DriftItem("BREAKING", "type_changed", "request.x", "type changed")
        assertNull(DocSyncUiHelpers.formatFieldTransition(emptyTypeItem, useChinese = true))
    }

    @Test
    fun matchesEndpointQuerySearchesMethodPathModuleAndDriftFields() {
        val drift = EndpointDrift(
            method = "POST",
            path = "/api/v1/orders/pay",
            severity = "BREAKING",
            items = listOf(
                DriftItem("BREAKING", "type_changed", "request.amount", "type changed", "integer", "string")
            )
        )
        assertTrue(DocSyncUiHelpers.matchesEndpointQuery(drift, "order-service", "post"))
        assertTrue(DocSyncUiHelpers.matchesEndpointQuery(drift, "order-service", "order-service"))
        assertTrue(DocSyncUiHelpers.matchesEndpointQuery(drift, "order-service", "amount"))
        assertTrue(DocSyncUiHelpers.matchesEndpointQuery(drift, "order-service", "order-service amount"))
        assertFalse(DocSyncUiHelpers.matchesEndpointQuery(drift, "order-service", "user-service"))
    }

    @Test
    fun mappingColumnsAdaptToPlatformConfigModeAndDisableUnusedColumns() {
        val apifoxCols = DocSyncUiHelpers.mappingColumnsForPlatform("apifox")
        assertEquals(4, apifoxCols.size)
        assertTrue(apifoxCols.all { it.enabled })

        val postmanCols = DocSyncUiHelpers.mappingColumnsForPlatform("postman")
        assertTrue(postmanCols[0].enabled)
        assertFalse(postmanCols[1].enabled)
        assertTrue(postmanCols[2].enabled)
        assertTrue(postmanCols[3].enabled)

        val specCols = DocSyncUiHelpers.mappingColumnsForPlatform("spec")
        assertTrue(specCols[0].enabled)
        assertFalse(specCols[1].enabled)
        assertFalse(specCols[2].enabled)
        assertTrue(specCols[3].enabled)

        // Config mode: CLI ignores column 1 (module/subproject ID), forwards column 2 for remote platforms
        val cfgApifoxCols = DocSyncUiHelpers.mappingColumnsForSource("config", "apifox")
        assertTrue(cfgApifoxCols[0].enabled)
        assertFalse(cfgApifoxCols[1].enabled)
        assertTrue(cfgApifoxCols[2].enabled)
        assertTrue(cfgApifoxCols[3].enabled)

        val cfgSpecCols = DocSyncUiHelpers.mappingColumnsForSource("config", "spec")
        assertTrue(cfgSpecCols[0].enabled)
        assertFalse(cfgSpecCols[1].enabled)
        assertFalse(cfgSpecCols[2].enabled)
        assertTrue(cfgSpecCols[3].enabled)
    }

    @Test
    fun validatePatchCoverageEnforcesExactOneToOneAndRejectsTrailingSlashOrTemplateAmbiguity() {
        val patchJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/v1/users/{id}": {
                  "get": { "summary": "Get user" }
                }
              }
            }
        """.trimIndent()

        // Normal single template param rename: {userId} <-> {id}
        val ok = DocSyncUiHelpers.validatePatchCoverage(listOf("GET /api/v1/users/{userId}"), patchJson)
        assertTrue(ok.isCompleteAndExact)

        // Trailing slash difference: expected BOTH GET /a and GET /a/, patch only returns GET /a -> MUST fail
        val singleSlashPatch = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/a": { "get": {} }
              }
            }
        """.trimIndent()
        val missingSlash = DocSyncUiHelpers.validatePatchCoverage(listOf("GET /a", "GET /a/"), singleSlashPatch)
        assertFalse(missingSlash.isCompleteAndExact)
        assertEquals(listOf("GET /a/"), missingSlash.missingEndpoints)

        // Reverse: expected only GET /a, patch returns BOTH GET /a and GET /a/ -> MUST fail
        val bothSlashPatch = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/a": { "get": {} },
                "/a/": { "get": {} }
              }
            }
        """.trimIndent()
        val extraSlash = DocSyncUiHelpers.validatePatchCoverage(listOf("GET /a"), bothSlashPatch)
        assertFalse(extraSlash.isCompleteAndExact)
        assertEquals(listOf("GET /a/"), extraSlash.extraEndpoints)

        // Ambiguous template match: two expected endpoints collapse to same template signature
        val ambiguous = DocSyncUiHelpers.validatePatchCoverage(
            listOf("GET /api/v1/users/{userId}", "GET /api/v1/users/{uid}"),
            patchJson
        )
        assertFalse(ambiguous.isCompleteAndExact)
        assertTrue(ambiguous.ambiguousEndpoints.isNotEmpty())

        // Missing selected endpoint
        val missing = DocSyncUiHelpers.validatePatchCoverage(
            listOf("GET /api/v1/users/{id}", "POST /api/v1/orders"),
            patchJson
        )
        assertFalse(missing.isCompleteAndExact)
        assertEquals(listOf("POST /api/v1/orders"), missing.missingEndpoints)
        assertTrue(missing.extraEndpoints.isEmpty())

        // Unexpected extra endpoint in patch
        val extraPatch = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/v1/users/{id}": { "get": {} },
                "/api/v1/secret": { "delete": {} }
              }
            }
        """.trimIndent()
        val extra = DocSyncUiHelpers.validatePatchCoverage(listOf("GET /api/v1/users/{id}"), extraPatch)
        assertFalse(extra.isCompleteAndExact)
        assertEquals(listOf("DELETE /api/v1/secret"), extra.extraEndpoints)

        // Invalid JSON
        val bad = DocSyncUiHelpers.validatePatchCoverage(listOf("GET /api/v1/users/{id}"), "not-json")
        assertFalse(bad.isCompleteAndExact)
        assertFalse(bad.validJson)
    }

    @Test
    fun stateDeepCopyAndEffectiveConfigFingerprintDetectRcFileAndMappingMutations() {
        val tmpDir = Files.createTempDirectory("docsync-fp-test-").toFile()
        try {
            val rcFile = File(tmpDir, ".docsyncrc.yaml")
            rcFile.writeText("apifox_project: 1001\n", StandardCharsets.UTF_8)

            val original = DocSyncSettings.State(
                docSourceType = "config",
                moduleMappings = mutableListOf(
                    com.docsync.jetbrains.settings.ModuleMapping("order-service", "10", "orders", "order-service")
                )
            )
            val snapshot = original.deepCopy()
            val fp1 = DocSyncUiHelpers.computeEffectiveConfigFingerprint(snapshot, tmpDir.absolutePath)

            // Mutating original's mutable list must NOT affect snapshot
            original.moduleMappings[0].apifoxTargetFolderId = "mutated-folder"
            assertEquals("orders", snapshot.moduleMappings[0].apifoxTargetFolderId)
            assertFalse(
                DocSyncUiHelpers.computeStateFingerprint(original) == DocSyncUiHelpers.computeStateFingerprint(snapshot)
            )

            // Mutating .docsyncrc.yaml must change effective config fingerprint
            rcFile.writeText("apifox_project: 2002\n", StandardCharsets.UTF_8)
            val fp2 = DocSyncUiHelpers.computeEffectiveConfigFingerprint(snapshot, tmpDir.absolutePath)
            assertFalse("RC file content change must invalidate fingerprint", fp1 == fp2)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun patchPreviewGroupTabDisablesExportForFailedOrBlankTabs() {
        val failedTab = PatchPreviewGroupTab(
            groupLabel = "order-service",
            endpointCount = 1,
            target = null,
            patchJson = "",
            errorMessage = "CLI exited with 1"
        )
        assertFalse(failedTab.hasExportableJson)
        assertFalse(failedTab.isValidForSync)

        val validTab = PatchPreviewGroupTab(
            groupLabel = "user-service",
            endpointCount = 1,
            target = null,
            patchJson = """{"openapi":"3.0.3","paths":{"/u":{"get":{}}}}""",
            errorMessage = null,
            coverage = PatchCoverageResult(true, emptyList(), emptyList())
        )
        assertTrue(validTab.hasExportableJson)
        assertTrue(validTab.isValidForSync)
    }

    @Test
    fun evaluateGroupedScanOutcomeCoversFullStateMatrix() {
        assertEquals(GroupedScanOutcome.ALL_SUCCEEDED, DocSyncUiHelpers.evaluateGroupedScanOutcome(3, 0, false))
        assertEquals(GroupedScanOutcome.PARTIAL_FAILURE, DocSyncUiHelpers.evaluateGroupedScanOutcome(2, 1, false))
        assertEquals(GroupedScanOutcome.ALL_FAILED, DocSyncUiHelpers.evaluateGroupedScanOutcome(0, 3, false))
        assertEquals(GroupedScanOutcome.CANCELED, DocSyncUiHelpers.evaluateGroupedScanOutcome(1, 0, true))
        assertEquals(GroupedScanOutcome.CANCELED, DocSyncUiHelpers.evaluateGroupedScanOutcome(0, 1, true))
    }

    @Test
    fun extractRealLocalJsonBaselineMatchesOnlyRealOpenApi3AndRejectsUnsafeStructures() {
        val tmpDir = Files.createTempDirectory("docsync-baseline-test-").toFile()
        try {
            val specJson = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/api/v1/orders": {
                      "post": {
                        "summary": "Create order",
                        "requestBody": {
                          "content": {
                            "application/json": {
                              "schema": { "${'$'}ref": "#/components/schemas/OrderReq" }
                            }
                          }
                        }
                      }
                    },
                    "/api/v1/unrelated": {
                      "get": { "summary": "Should not be included" }
                    }
                  },
                  "components": {
                    "schemas": {
                      "OrderReq": {
                        "type": "object",
                        "properties": { "amount": { "type": "integer" } }
                      },
                      "UnrelatedSchema": {
                        "type": "object"
                      }
                    }
                  }
                }
            """.trimIndent()
            File(tmpDir, "openapi.json").writeText(specJson, StandardCharsets.UTF_8)

            val patchJson = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/api/v1/orders": {
                      "post": {
                        "summary": "Create order",
                        "requestBody": {
                          "content": {
                            "application/json": {
                              "schema": { "${'$'}ref": "#/components/schemas/OrderReq" }
                            }
                          }
                        }
                      }
                    }
                  },
                  "components": {
                    "schemas": {
                      "OrderReq": {
                        "type": "object",
                        "properties": { "amount": { "type": "string" } }
                      }
                    }
                  }
                }
            """.trimIndent()

            val specState = DocSyncSettings.State(docSourceType = "spec", specPath = "openapi.json")
            val matched = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                state = specState,
                projectBasePath = tmpDir.absolutePath,
                method = "POST",
                path = "/api/v1/orders",
                patchJson = patchJson
            )
            assertTrue(matched is LocalBaselineResult.MatchedJson)
            val m = matched as LocalBaselineResult.MatchedJson
            assertTrue(m.leftJson.contains("\"integer\""))
            assertTrue(m.rightJson.contains("\"string\""))
            assertFalse(m.leftJson.contains("/api/v1/unrelated"))
            assertFalse(m.leftJson.contains("UnrelatedSchema"))

            // 1. Nested same-name $ref (#/components/schemas/OrderReq/properties/amount) MUST be rejected
            val nestedRefSpec = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/api/v1/orders": {
                      "post": {
                        "requestBody": {
                          "content": {
                            "application/json": {
                              "schema": { "${'$'}ref": "#/components/schemas/OrderReq/properties/amount" }
                            }
                          }
                        }
                      }
                    }
                  },
                  "components": {
                    "schemas": {
                      "OrderReq": { "type": "object", "properties": { "amount": { "type": "integer" } } },
                      "amount": { "type": "boolean" }
                    }
                  }
                }
            """.trimIndent()
            File(tmpDir, "nested-ref.json").writeText(nestedRefSpec, StandardCharsets.UTF_8)
            val nestedRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "nested-ref.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(nestedRes is LocalBaselineResult.Unavailable)

            // 2. Swagger 2.0 definitions namespace MUST return Unavailable (no cross-namespace diff)
            val swagger2Spec = """
                {
                  "swagger": "2.0",
                  "paths": {
                    "/api/v1/orders": {
                      "post": {
                        "parameters": [{ "in": "body", "name": "body", "schema": { "${'$'}ref": "#/definitions/OrderReq" } }]
                      }
                    }
                  },
                  "definitions": {
                    "OrderReq": { "type": "object" }
                  }
                }
            """.trimIndent()
            File(tmpDir, "swagger2.json").writeText(swagger2Spec, StandardCharsets.UTF_8)
            val swagger2Res = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "swagger2.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(swagger2Res is LocalBaselineResult.Unavailable)

            // 3. Path-level $ref MUST return Unavailable
            val pathRefSpec = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/api/v1/orders": {
                      "${'$'}ref": "./external-paths.json#/orders",
                      "post": { "summary": "Create order" }
                    }
                  }
                }
            """.trimIndent()
            File(tmpDir, "path-ref.json").writeText(pathRefSpec, StandardCharsets.UTF_8)
            val pathRefRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "path-ref.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(pathRefRes is LocalBaselineResult.Unavailable)

            // 4. Null / non-object nodes (paths: null, components.schemas.OrderReq: null) MUST not throw
            File(tmpDir, "null-nodes.json").writeText("""{"openapi":"3.0.3","paths":null}""", StandardCharsets.UTF_8)
            val nullRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "null-nodes.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(nullRes is LocalBaselineResult.Unavailable)

            File(tmpDir, "array-root.json").writeText("""[1,2,3]""", StandardCharsets.UTF_8)
            val arrRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "array-root.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(arrRes is LocalBaselineResult.Unavailable)

            // 5. Remote platform -> Unavailable
            val remoteState = DocSyncSettings.State(docSourceType = "apifox", apifoxProjectId = "10293")
            val remoteRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                remoteState, tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(remoteRes is LocalBaselineResult.Unavailable)

            // 6. YAML -> Unavailable
            File(tmpDir, "openapi.yaml").writeText("openapi: 3.0.3\npaths: {}\n", StandardCharsets.UTF_8)
            val yamlRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "openapi.yaml"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(yamlRes is LocalBaselineResult.Unavailable)

            // 7. Path-level shared inline parameters -> included accurately in leftJson
            val pathParamsSpec = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/api/v1/orders": {
                      "parameters": [
                        { "name": "X-Tenant-Id", "in": "header", "required": true, "schema": { "type": "string" } }
                      ],
                      "post": { "summary": "Create order" }
                    }
                  }
                }
            """.trimIndent()
            File(tmpDir, "path-params.json").writeText(pathParamsSpec, StandardCharsets.UTF_8)
            val paramsRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "path-params.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(paramsRes is LocalBaselineResult.MatchedJson)
            assertTrue((paramsRes as LocalBaselineResult.MatchedJson).leftJson.contains("X-Tenant-Id"))

            // 8. Path-level shared parameters containing external $ref -> Unavailable
            val pathParamsRefSpec = """
                {
                  "openapi": "3.0.3",
                  "paths": {
                    "/api/v1/orders": {
                      "parameters": [
                        { "${'$'}ref": "./common.json#/parameters/TenantHeader" }
                      ],
                      "post": { "summary": "Create order" }
                    }
                  }
                }
            """.trimIndent()
            File(tmpDir, "path-params-ref.json").writeText(pathParamsRefSpec, StandardCharsets.UTF_8)
            val paramsRefRes = DocSyncUiHelpers.extractRealLocalJsonBaseline(
                DocSyncSettings.State(docSourceType = "spec", specPath = "path-params-ref.json"),
                tmpDir.absolutePath, "POST", "/api/v1/orders", patchJson
            )
            assertTrue(paramsRefRes is LocalBaselineResult.Unavailable)
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun buildDocumentSideSummaryFormatsRealDriftWithoutFabricatingJson() {
        val drift = EndpointDrift(
            method = "PUT",
            path = "/api/v1/orders/{id}",
            severity = "BREAKING",
            items = listOf(
                DriftItem("BREAKING", "type_changed", "request.amount", "type changed", "integer", "string")
            ),
            sourceFile = "order-service/OrderController.java",
            line = 55
        )
        val summary = EndpointDiffViewer.buildDocumentSideSummary(drift)
        assertTrue(summary.contains("PUT /api/v1/orders/{id}"))
        assertTrue(summary.contains("order-service/OrderController.java:55"))
        assertTrue(summary.contains("integer → string"))
    }

    @Test
    fun monochromeToolWindowIconsExistAndAvoidHardcodedGreen() {
        val lightStream = javaClass.getResourceAsStream("/icons/toolWindowDocSync.svg")
        val darkStream = javaClass.getResourceAsStream("/icons/toolWindowDocSync_dark.svg")
        assertNotNull("Missing light monochrome toolWindow icon", lightStream)
        assertNotNull("Missing dark monochrome toolWindow icon", darkStream)
        val lightSvg = lightStream!!.bufferedReader(StandardCharsets.UTF_8).readText()
        val darkSvg = darkStream!!.bufferedReader(StandardCharsets.UTF_8).readText()
        assertTrue(lightSvg.contains("#6C707E"))
        assertTrue(darkSvg.contains("#CED0D6"))
        assertFalse(lightSvg.contains("#10B981"))
        assertFalse(darkSvg.contains("#10B981"))
    }
}
