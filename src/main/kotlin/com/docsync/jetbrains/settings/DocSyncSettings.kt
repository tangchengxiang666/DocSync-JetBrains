package com.docsync.jetbrains.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project

data class ModuleMapping(
    var moduleOrPath: String = "",
    var apifoxModuleId: String = "",
    var apifoxTargetFolderId: String = "",
    var srcDirOverride: String = ""
) {
    fun copyItem(): ModuleMapping = ModuleMapping(
        moduleOrPath = moduleOrPath,
        apifoxModuleId = apifoxModuleId,
        apifoxTargetFolderId = apifoxTargetFolderId,
        srcDirOverride = srcDirOverride
    )
}

data class ResolvedTarget(
    val srcDir: String,
    val apifoxModuleId: String,
    val apifoxTargetFolderId: String,
    val matchedRule: String? = null
)

@State(
    name = "DocSyncSettings",
    storages = [Storage("docsync.xml")]
)
class DocSyncSettings(private val project: Project) : PersistentStateComponent<DocSyncSettings.State> {

    data class State(
        var cliPath: String = "docsync",
        var srcDir: String = "",
        var docSourceType: String = "", // "", "apifox", "spec", "spec_url", "config"
        var specPath: String = "",
        var specUrl: String = "",
        var apifoxProjectId: String = "",
        var apifoxModuleId: String = "",
        var apifoxTargetFolderId: String = "",
        var apifoxBaseUrl: String = "",
        var apifoxOverwriteBehavior: String = "OVERWRITE_EXISTING",
        var gitDiffBase: String = "origin/main",
        var uiLang: String = "auto",
        var autoCheckOnSave: Boolean = true,
        var checkDescriptions: Boolean = false,
        var moduleMappings: MutableList<ModuleMapping> = mutableListOf()
    )

    fun effectiveDocSourceType(): String {
        val explicit = myState.docSourceType.trim().lowercase()
        if (explicit in listOf("apifox", "spec", "spec_url", "config")) {
            return explicit
        }
        return when {
            myState.apifoxProjectId.isNotBlank() -> "apifox"
            myState.specPath.isNotBlank() -> "spec"
            myState.specUrl.isNotBlank() -> "spec_url"
            else -> "apifox"
        }
    }

    private var myState = State()

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    fun resolveTarget(moduleName: String?, relativeFilePath: String?): ResolvedTarget {
        val s = myState
        val normMod = moduleName?.trim().orEmpty()
        val normPath = relativeFilePath?.replace('\\', '/')?.trimStart('/')?.trim().orEmpty()

        val validRules = s.moduleMappings.filter { it.moduleOrPath.isNotBlank() }

        // 1. Exact module name match (case-insensitive)
        var matched: ModuleMapping? = if (normMod.isNotEmpty()) {
            validRules.firstOrNull { it.moduleOrPath.trim().equals(normMod, ignoreCase = true) }
        } else {
            null
        }

        // 2. Longest path prefix match (e.g. "services/eldercare-social" or "eldercare-social")
        if (matched == null && normPath.isNotEmpty()) {
            matched = validRules
                .map { rule ->
                    val prefix = rule.moduleOrPath.replace('\\', '/').trim().trim('/')
                    rule to prefix
                }
                .filter { (_, prefix) ->
                    prefix.isNotEmpty() && (
                        normPath.equals(prefix, ignoreCase = true) ||
                            normPath.startsWith("$prefix/", ignoreCase = true)
                        )
                }
                .maxByOrNull { (_, prefix) -> prefix.length }
                ?.first
        }

        return if (matched != null) {
            ResolvedTarget(
                srcDir = matched.srcDirOverride.trim().ifBlank { s.srcDir },
                apifoxModuleId = matched.apifoxModuleId.trim().ifBlank { s.apifoxModuleId },
                apifoxTargetFolderId = matched.apifoxTargetFolderId.trim().ifBlank { s.apifoxTargetFolderId },
                matchedRule = matched.moduleOrPath.trim()
            )
        } else {
            ResolvedTarget(
                srcDir = s.srcDir,
                apifoxModuleId = s.apifoxModuleId,
                apifoxTargetFolderId = s.apifoxTargetFolderId,
                matchedRule = null
            )
        }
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
