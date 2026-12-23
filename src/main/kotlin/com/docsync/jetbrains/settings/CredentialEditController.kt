package com.docsync.jetbrains.settings

enum class CredentialFieldKey {
    APIFOX,
    POSTMAN,
    YAPI,
    APIPOST
}

/**
 * Pure state machine for asynchronous PasswordSafe credential loading and editing in DocSyncConfigurable.
 * - Tracks per-field editVersion and committedVersion so a late async preload can NEVER overwrite
 *   a field that was edited or already committed via Apply in the same session.
 * - Distinguishes unloaded-untouched fields from explicitly cleared fields.
 * - Provides a snapshot for background connection tests so unloaded-untouched fields can be loaded
 *   from PasswordSafe off EDT without falsely reporting missing credentials, while explicit clears
 *   are respected and never revert to old stored values.
 */
class CredentialEditController {

    private data class FieldState(
        var loaded: Boolean = false,
        var loadedValue: String = "",
        var currentValue: String = "",
        var dirty: Boolean = false,
        var editVersion: Long = 0L,
        var committedVersion: Long = 0L
    ) {
        val isLocallyKnown: Boolean
            get() = loaded || dirty || editVersion > 0L || committedVersion > 0L
    }

    data class ConnectionTestFieldSnapshot(
        val locallyKnown: Boolean,
        val currentValue: String
    )

    private var sessionVersion: Long = 0L
    private val fields = LinkedHashMap<CredentialFieldKey, FieldState>().apply {
        for (k in CredentialFieldKey.entries) {
            put(k, FieldState())
        }
    }

    fun beginReset(): Long {
        sessionVersion++
        for (st in fields.values) {
            st.loaded = false
            st.loadedValue = ""
            st.currentValue = ""
            st.dirty = false
            st.editVersion = 0L
            st.committedVersion = 0L
        }
        return sessionVersion
    }

    fun dispose() {
        sessionVersion++
    }

    fun onUserEdit(key: CredentialFieldKey, rawValue: String) {
        val st = fields.getValue(key)
        st.currentValue = rawValue.trim()
        st.dirty = true
        st.editVersion++
    }

    /**
     * Applies asynchronously loaded stored tokens if the session is still current.
     * Rejects any field that has been edited or already committed (editVersion > 0 or committedVersion > 0).
     * Returns only those untouched fields that should populate UI password fields.
     */
    fun onAsyncLoaded(expectedSession: Long, stored: PlatformTokens): Map<CredentialFieldKey, String> {
        if (expectedSession != sessionVersion) return emptyMap()
        val uiUpdates = LinkedHashMap<CredentialFieldKey, String>()
        applyLoaded(CredentialFieldKey.APIFOX, stored.apifoxToken.trim(), uiUpdates)
        applyLoaded(CredentialFieldKey.POSTMAN, stored.postmanApiKey.trim(), uiUpdates)
        applyLoaded(CredentialFieldKey.YAPI, stored.yapiToken.trim(), uiUpdates)
        applyLoaded(CredentialFieldKey.APIPOST, stored.apipostToken.trim(), uiUpdates)
        return uiUpdates
    }

    private fun applyLoaded(
        key: CredentialFieldKey,
        storedValue: String,
        uiUpdates: MutableMap<CredentialFieldKey, String>
    ) {
        val st = fields.getValue(key)
        // Reject stale preload for any field already edited or committed in this session
        if (st.dirty || st.editVersion > 0L || st.committedVersion > 0L) {
            return
        }
        st.loaded = true
        st.loadedValue = storedValue
        st.currentValue = storedValue
        uiUpdates[key] = storedValue
    }

    fun isModified(): Boolean {
        return fields.values.any { st ->
            st.dirty && (!st.loaded || st.currentValue != st.loadedValue)
        }
    }

    /**
     * Returns ONLY the credential fields actually modified by the user and commits their baseline state.
     * Unloaded, untouched fields are never returned and thus never overwritten in PasswordSafe.
     */
    fun commitAndBuildApplyPatch(): Map<CredentialFieldKey, String> {
        val patch = LinkedHashMap<CredentialFieldKey, String>()
        for ((key, st) in fields) {
            if (st.dirty && (!st.loaded || st.currentValue != st.loadedValue)) {
                patch[key] = st.currentValue
                st.loaded = true
                st.loadedValue = st.currentValue
                st.dirty = false
                st.committedVersion = st.editVersion.coerceAtLeast(st.committedVersion + 1L)
            }
        }
        return patch
    }

    fun snapshotForConnectionTest(): Map<CredentialFieldKey, ConnectionTestFieldSnapshot> {
        val snap = LinkedHashMap<CredentialFieldKey, ConnectionTestFieldSnapshot>()
        for ((key, st) in fields) {
            snap[key] = ConnectionTestFieldSnapshot(
                locallyKnown = st.isLocallyKnown,
                currentValue = st.currentValue
            )
        }
        return snap
    }

    companion object {
        /**
         * Resolves effective tokens for a connection test off EDT.
         * - For locally known fields (loaded, edited, or explicitly cleared): uses currentValue, falling back to env only if blank.
         * - For unloaded & untouched fields: uses storedTokens from PasswordSafe, falling back to env if blank.
         */
        fun resolveTokensForConnectionTest(
            snapshot: Map<CredentialFieldKey, ConnectionTestFieldSnapshot>,
            storedTokensProvider: () -> PlatformTokens,
            envProvider: (String) -> String? = { System.getenv(it) }
        ): PlatformTokens {
            val needStored = snapshot.values.any { !it.locallyKnown }
            val stored = if (needStored) storedTokensProvider() else PlatformTokens()

            fun resolveOne(key: CredentialFieldKey, storedVal: String, envVar: String): String {
                val fieldSnap = snapshot[key]
                val primary = if (fieldSnap == null || !fieldSnap.locallyKnown) {
                    storedVal.trim()
                } else {
                    fieldSnap.currentValue.trim()
                }
                return primary.ifBlank { envProvider(envVar)?.trim().orEmpty() }
            }

            return PlatformTokens(
                apifoxToken = resolveOne(CredentialFieldKey.APIFOX, stored.apifoxToken, "APIFOX_ACCESS_TOKEN"),
                postmanApiKey = resolveOne(CredentialFieldKey.POSTMAN, stored.postmanApiKey, "POSTMAN_API_KEY"),
                yapiToken = resolveOne(CredentialFieldKey.YAPI, stored.yapiToken, "YAPI_TOKEN"),
                apipostToken = resolveOne(CredentialFieldKey.APIPOST, stored.apipostToken, "APIPOST_TOKEN")
            )
        }
    }
}
