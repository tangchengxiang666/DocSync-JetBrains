package com.docsync.jetbrains.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CredentialEditControllerTest {

    @Test
    fun applyBeforeAsyncLoadDoesNotWipeUntouchedCredentials() {
        val ctrl = CredentialEditController()
        val session = ctrl.beginReset()

        // User edits an unrelated setting (e.g. gitDiffBase) and clicks Apply before async PasswordSafe load completes
        assertFalse(ctrl.isModified())
        val patch = ctrl.commitAndBuildApplyPatch()
        assertTrue("Untouched unloaded credentials must NOT be written on Apply", patch.isEmpty())

        // Late async preload arrives afterwards -> still populates untouched fields without marking modified
        val uiUpdates = ctrl.onAsyncLoaded(
            session,
            PlatformTokens(
                apifoxToken = "apifox-stored",
                postmanApiKey = "postman-stored",
                yapiToken = "yapi-stored",
                apipostToken = "apipost-stored"
            )
        )
        assertEquals("apifox-stored", uiUpdates[CredentialFieldKey.APIFOX])
        assertEquals("postman-stored", uiUpdates[CredentialFieldKey.POSTMAN])
        assertEquals("yapi-stored", uiUpdates[CredentialFieldKey.YAPI])
        assertEquals("apipost-stored", uiUpdates[CredentialFieldKey.APIPOST])
        assertFalse(ctrl.isModified())
    }

    @Test
    fun editThenApplyThenSameSessionStalePreloadMustNotOverwriteCommittedValue() {
        val ctrl = CredentialEditController()
        val session = ctrl.beginReset()

        // User edits Apifox token and clicks Apply BEFORE initial async preload returns
        ctrl.onUserEdit(CredentialFieldKey.APIFOX, "brand-new-token")
        assertTrue(ctrl.isModified())
        val patch = ctrl.commitAndBuildApplyPatch()
        assertEquals(mapOf(CredentialFieldKey.APIFOX to "brand-new-token"), patch)
        assertFalse(ctrl.isModified())

        // Now the stale same-session preload returns with old PasswordSafe values
        val uiUpdates = ctrl.onAsyncLoaded(
            session,
            PlatformTokens(apifoxToken = "stale-old-token", yapiToken = "stored-yapi")
        )
        // Must NOT overwrite committed Apifox token, while untouched YApi token is still populated
        assertFalse(uiUpdates.containsKey(CredentialFieldKey.APIFOX))
        assertEquals("stored-yapi", uiUpdates[CredentialFieldKey.YAPI])
        assertFalse(ctrl.isModified())

        // Connection test snapshot must still see "brand-new-token", NOT "stale-old-token"
        val resolved = CredentialEditController.resolveTokensForConnectionTest(
            snapshot = ctrl.snapshotForConnectionTest(),
            storedTokensProvider = { PlatformTokens(apifoxToken = "stale-old-token") },
            envProvider = { null }
        )
        assertEquals("brand-new-token", resolved.apifoxToken)
        assertEquals("stored-yapi", resolved.yapiToken)
    }

    @Test
    fun explicitClearBeforePreloadIsRespectedByApplyStalePreloadAndConnectionTest() {
        val ctrl = CredentialEditController()
        val session = ctrl.beginReset()

        // User explicitly clears Apifox token before preload finishes
        ctrl.onUserEdit(CredentialFieldKey.APIFOX, "")
        assertTrue(ctrl.isModified())
        val patch = ctrl.commitAndBuildApplyPatch()
        assertEquals(mapOf(CredentialFieldKey.APIFOX to ""), patch)

        // Late preload arrives with old stored token -> must NOT restore old value
        val uiUpdates = ctrl.onAsyncLoaded(session, PlatformTokens(apifoxToken = "old-stored-secret"))
        assertFalse(uiUpdates.containsKey(CredentialFieldKey.APIFOX))

        // Connection test must NOT restore old-stored-secret for explicitly cleared field
        val resolved = CredentialEditController.resolveTokensForConnectionTest(
            snapshot = ctrl.snapshotForConnectionTest(),
            storedTokensProvider = { PlatformTokens(apifoxToken = "old-stored-secret") },
            envProvider = { null }
        )
        assertEquals("", resolved.apifoxToken)
    }

    @Test
    fun connectionTestBeforePreloadLoadsUntouchedStoredTokensOffEdtWithoutFalseMissing() {
        val ctrl = CredentialEditController()
        ctrl.beginReset()

        // Neither loaded nor edited yet -> connection test must fetch stored token from provider
        val snap = ctrl.snapshotForConnectionTest()
        val resolved = CredentialEditController.resolveTokensForConnectionTest(
            snapshot = snap,
            storedTokensProvider = { PlatformTokens(apifoxToken = "stored-apifox", postmanApiKey = "stored-pm") },
            envProvider = { env -> if (env == "YAPI_TOKEN") "env-yapi" else null }
        )
        assertEquals("stored-apifox", resolved.apifoxToken)
        assertEquals("stored-pm", resolved.postmanApiKey)
        assertEquals("env-yapi", resolved.yapiToken)
    }

    @Test
    fun singleFieldEditBeforeAsyncLoadWritesOnlyEditedFieldAndPreservesOthers() {
        val ctrl = CredentialEditController()
        val session = ctrl.beginReset()

        ctrl.onUserEdit(CredentialFieldKey.YAPI, "new-yapi-token")
        assertTrue(ctrl.isModified())

        val uiUpdates = ctrl.onAsyncLoaded(
            session,
            PlatformTokens(apifoxToken = "old-apifox", yapiToken = "old-yapi")
        )
        assertEquals("old-apifox", uiUpdates[CredentialFieldKey.APIFOX])
        assertFalse(uiUpdates.containsKey(CredentialFieldKey.YAPI))
        assertTrue(ctrl.isModified())

        val patch = ctrl.commitAndBuildApplyPatch()
        assertEquals(mapOf(CredentialFieldKey.YAPI to "new-yapi-token"), patch)
        assertFalse(ctrl.isModified())
    }

    @Test
    fun rapidConsecutiveAppliesFollowedByImmediateResetStayConsistent() {
        val ctrl = CredentialEditController()
        val session1 = ctrl.beginReset()
        ctrl.onAsyncLoaded(
            session1,
            PlatformTokens(apifoxToken = "tok-a", postmanApiKey = "tok-p")
        )

        ctrl.onUserEdit(CredentialFieldKey.APIFOX, "   ")
        assertEquals(mapOf(CredentialFieldKey.APIFOX to ""), ctrl.commitAndBuildApplyPatch())

        ctrl.onUserEdit(CredentialFieldKey.POSTMAN, "tok-p-2")
        assertEquals(mapOf(CredentialFieldKey.POSTMAN to "tok-p-2"), ctrl.commitAndBuildApplyPatch())
        assertTrue(ctrl.commitAndBuildApplyPatch().isEmpty())

        // Immediate reset starts a new session; old session callback is discarded
        val session2 = ctrl.beginReset()
        assertTrue(ctrl.onAsyncLoaded(session1, PlatformTokens(apifoxToken = "stale")).isEmpty())
        val freshUpdates = ctrl.onAsyncLoaded(session2, PlatformTokens(apifoxToken = "", postmanApiKey = "tok-p-2"))
        assertEquals("tok-p-2", freshUpdates[CredentialFieldKey.POSTMAN])
        assertFalse(ctrl.isModified())
    }

    @Test
    fun staleAsyncLoadAfterDisposeIsDiscarded() {
        val ctrl = CredentialEditController()
        val session = ctrl.beginReset()
        ctrl.dispose()
        val afterDispose = ctrl.onAsyncLoaded(session, PlatformTokens(apifoxToken = "ghost-tok"))
        assertTrue(afterDispose.isEmpty())
    }
}
