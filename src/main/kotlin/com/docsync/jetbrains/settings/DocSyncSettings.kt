package com.docsync.jetbrains.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project

@State(
    name = "DocSyncSettings",
    storages = [Storage("docsync.xml")]
)
class DocSyncSettings(private val project: Project) : PersistentStateComponent<DocSyncSettings.State> {

    data class State(
        var cliPath: String = "docsync",
        var srcDir: String = "",
        var specPath: String = "",
        var specUrl: String = "",
        var apifoxProjectId: String = "",
        var apifoxModuleId: String = "",
        var apifoxTargetFolderId: String = "",
        var apifoxBaseUrl: String = "",
        var uiLang: String = "auto"
    )

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    private fun tokenCredentialAttributes(): CredentialAttributes =
        CredentialAttributes(generateServiceName("DocSync", "ApifoxToken:${project.basePath ?: project.name}"))

    fun getApifoxToken(): String {
        val stored = PasswordSafe.instance.getPassword(tokenCredentialAttributes())
        if (!stored.isNullOrBlank()) return stored.trim()
        return System.getenv("APIFOX_ACCESS_TOKEN")?.trim().orEmpty()
    }

    fun setApifoxToken(token: String) {
        val attrs = tokenCredentialAttributes()
        if (token.isBlank()) {
            PasswordSafe.instance.set(attrs, null)
        } else {
            PasswordSafe.instance.set(attrs, Credentials("apifox", token.trim()))
        }
    }

    companion object {
        fun getInstance(project: Project): DocSyncSettings =
            project.getService(DocSyncSettings::class.java)
    }
}
