package com.docsync.jetbrains.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.charset.StandardCharsets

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
        var checkBeforeCommit: Boolean = true,
        var checkDescriptions: Boolean = false,
        var moduleMappings: MutableList<ModuleMapping> = mutableListOf()
    )

    fun effectiveDocSourceType(): String = effectiveDocSourceType(myState)

    fun isDocSourceConfigured(projectBasePath: String? = project.basePath): Boolean =
        isDocSourceConfigured(myState, getApifoxToken(), projectBasePath)

    fun isApifoxSyncConfigured(projectBasePath: String? = project.basePath): Boolean =
        isApifoxSyncConfigured(myState, getApifoxToken(), projectBasePath)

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

        // 2. Longest path prefix match (e.g. "services/order-service" or "order-service")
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
        private val RC_SPEC_REGEX = Regex("""^\s*spec\s*:\s*(.+)$""")
        private val RC_SPEC_URL_REGEX = Regex("""^\s*spec_url\s*:\s*(.+)$""")
        private val RC_APIFOX_PROJECT_REGEX = Regex("""^\s*apifox_project\s*:\s*(.+)$""")

        fun getInstance(project: Project): DocSyncSettings =
            project.getService(DocSyncSettings::class.java)

        fun effectiveDocSourceType(state: State): String {
            val explicit = state.docSourceType.trim().lowercase()
            if (explicit in listOf("apifox", "spec", "spec_url", "config")) {
                return explicit
            }
            return when {
                state.apifoxProjectId.isNotBlank() -> "apifox"
                state.specPath.isNotBlank() -> "spec"
                state.specUrl.isNotBlank() -> "spec_url"
                else -> "apifox"
            }
        }

        fun isDocSourceConfigured(state: State, apifoxToken: String, projectBasePath: String?): Boolean {
            val explicit = state.docSourceType.trim().lowercase()
            return when (effectiveDocSourceType(state)) {
                "apifox" -> {
                    if (state.apifoxProjectId.isNotBlank() && apifoxToken.isNotBlank()) {
                        true
                    } else if (explicit.isBlank() && state.apifoxProjectId.isBlank()) {
                        hasValidDocSourceInRcFile(projectBasePath, apifoxToken)
                    } else {
                        false
                    }
                }
                "spec" -> isExistingLocalFile(state.specPath, projectBasePath)
                "spec_url" -> state.specUrl.isNotBlank()
                "config" -> hasValidDocSourceInRcFile(projectBasePath, apifoxToken)
                else -> hasValidDocSourceInRcFile(projectBasePath, apifoxToken)
            }
        }

        fun isApifoxSyncConfigured(state: State, apifoxToken: String, projectBasePath: String?): Boolean {
            if (apifoxToken.isBlank()) return false
            if (state.apifoxProjectId.isNotBlank()) return true
            val rcFile = findRcFile(projectBasePath) ?: return false
            return parseRcDocSources(rcFile).apifoxProject.isNotBlank()
        }

        private data class RcDocSources(
            val spec: String = "",
            val specUrl: String = "",
            val apifoxProject: String = ""
        )

        private fun findRcFile(projectBasePath: String?): File? {
            if (projectBasePath.isNullOrBlank()) return null
            val yaml = File(projectBasePath, ".docsyncrc.yaml")
            if (yaml.isFile) return yaml
            val yml = File(projectBasePath, ".docsyncrc.yml")
            if (yml.isFile) return yml
            return null
        }

        private fun hasValidDocSourceInRcFile(projectBasePath: String?, apifoxToken: String): Boolean {
            val rcFile = findRcFile(projectBasePath) ?: return false
            val sources = parseRcDocSources(rcFile)
            if (sources.spec.isNotBlank() && isExistingLocalFile(sources.spec, projectBasePath)) return true
            if (sources.specUrl.isNotBlank()) return true
            if (sources.apifoxProject.isNotBlank() && apifoxToken.isNotBlank()) return true
            return false
        }

        private fun parseRcDocSources(rcFile: File): RcDocSources {
            var spec = ""
            var specUrl = ""
            var apifoxProject = ""
            try {
                for (rawLine in rcFile.readLines(StandardCharsets.UTF_8)) {
                    val trimmed = rawLine.trim()
                    if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                    RC_SPEC_REGEX.matchEntire(rawLine)?.let {
                        val v = cleanYamlValue(it.groupValues[1])
                        if (v.isNotEmpty()) spec = v
                    }
                    RC_SPEC_URL_REGEX.matchEntire(rawLine)?.let {
                        val v = cleanYamlValue(it.groupValues[1])
                        if (v.isNotEmpty()) specUrl = v
                    }
                    RC_APIFOX_PROJECT_REGEX.matchEntire(rawLine)?.let {
                        val v = cleanYamlValue(it.groupValues[1])
                        if (v.isNotEmpty()) apifoxProject = v
                    }
                }
            } catch (_: Exception) {
                return RcDocSources()
            }
            return RcDocSources(spec = spec, specUrl = specUrl, apifoxProject = apifoxProject)
        }

        private fun cleanYamlValue(raw: String): String {
            var s = raw.trim()
            if (s.isEmpty() || s.startsWith("#")) return ""
            if (s.startsWith("\"") || s.startsWith("'")) {
                val quote = s.first()
                val endIdx = s.indexOf(quote, startIndex = 1)
                if (endIdx > 0) {
                    return s.substring(1, endIdx).trim()
                }
            }
            val commentIdx = s.indexOf(" #")
            if (commentIdx >= 0) {
                s = s.substring(0, commentIdx).trim()
            }
            return s.trim('"', '\'', ' ')
        }

        private fun isExistingLocalFile(specPath: String, projectBasePath: String?): Boolean {
            val trimmed = specPath.trim()
            if (trimmed.isEmpty()) return false
            val f = File(trimmed)
            val resolved = if (f.isAbsolute || projectBasePath.isNullOrBlank()) f else File(projectBasePath, trimmed)
            return resolved.isFile
        }
    }
}
