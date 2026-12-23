package com.docsync.jetbrains.settings

import com.intellij.credentialStore.CredentialAttributes
import com.intellij.credentialStore.Credentials
import com.intellij.credentialStore.generateServiceName
import com.intellij.ide.passwordSafe.PasswordSafe
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.project.Project
import com.intellij.util.concurrency.AppExecutorUtil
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

data class PlatformTokens(
    val apifoxToken: String = "",
    val postmanApiKey: String = "",
    val yapiToken: String = "",
    val apipostToken: String = ""
)

@State(
    name = "DocSyncSettings",
    storages = [Storage("docsync.xml")]
)
class DocSyncSettings(private val project: Project) : PersistentStateComponent<DocSyncSettings.State> {

    data class State(
        var cliPath: String = "docsync",
        var srcDir: String = "",
        var docSourceType: String = "", // "", "apifox", "postman", "yapi", "apipost", "spec", "spec_url", "config"
        var specPath: String = "",
        var specUrl: String = "",
        var apifoxProjectId: String = "",
        var apifoxModuleId: String = "",
        var apifoxTargetFolderId: String = "",
        var apifoxBaseUrl: String = "",
        var apifoxOverwriteBehavior: String = "OVERWRITE_EXISTING",
        var postmanCollection: String = "",
        var postmanBaseUrl: String = "",
        var postmanTargetFolder: String = "",
        var yapiUrl: String = "",
        var yapiProjectId: String = "",
        var yapiCat: String = "",
        var yapiMerge: String = "good",
        var apipostProjectId: String = "",
        var apipostUrl: String = "",
        var apipostTargetFolder: String = "",
        var apipostOverwriteBehavior: String = "OVERWRITE_EXISTING",
        var gitDiffBase: String = "origin/main",
        var uiLang: String = "auto",
        var autoCheckOnSave: Boolean = true,
        var checkBeforeCommit: Boolean = true,
        var checkDescriptions: Boolean = false,
        var moduleMappings: MutableList<ModuleMapping> = mutableListOf()
    ) {
        fun deepCopy(): State = copy(
            moduleMappings = moduleMappings.map { it.copyItem() }.toMutableList()
        )
    }

    private var myState = State()

    @Volatile
    private var cachedTokens: PlatformTokens? = null

    @Volatile
    private var tokenPreloadScheduled: Boolean = false

    override fun getState(): State = myState

    override fun loadState(state: State) {
        myState = state
    }

    fun effectiveDocSourceType(): String = effectiveDocSourceType(myState)

    fun activePlatformKey(projectBasePath: String? = project.basePath): String =
        activePlatformKey(myState, projectBasePath)

    fun activePlatformDisplayName(projectBasePath: String? = project.basePath): String =
        activePlatformDisplayName(myState, projectBasePath)

    /**
     * Loads all platform tokens from PasswordSafe / env vars.
     * Must be called off EDT.
     */
    fun loadTokens(): PlatformTokens {
        val tokens = PlatformTokens(
            apifoxToken = getApifoxToken(),
            postmanApiKey = getPostmanApiKey(),
            yapiToken = getYapiToken(),
            apipostToken = getApipostToken()
        )
        cachedTokens = tokens
        return tokens
    }

    /**
     * Loads all platform tokens stored directly in PasswordSafe (without env var fallback).
     * Must be called off EDT.
     */
    fun loadStoredTokensOnly(): PlatformTokens {
        return PlatformTokens(
            apifoxToken = readStoredPasswordOnly("ApifoxToken"),
            postmanApiKey = readStoredPasswordOnly("PostmanApiKey"),
            yapiToken = readStoredPasswordOnly("YapiToken"),
            apipostToken = readStoredPasswordOnly("ApipostToken")
        )
    }

    /**
     * Loads PasswordSafe-only tokens off EDT for Settings UI initialization so env vars
     * are not accidentally written into PasswordSafe on Apply.
     */
    fun preloadStoredTokensAsync(onLoaded: (PlatformTokens) -> Unit) {
        AppExecutorUtil.getAppExecutorService().execute {
            if (project.isDisposed) return@execute
            val stored = loadStoredTokensOnly()
            // Also refresh effective cachedTokens (stored + env fallback)
            cachedTokens = PlatformTokens(
                apifoxToken = stored.apifoxToken.ifBlank { System.getenv("APIFOX_ACCESS_TOKEN")?.trim().orEmpty() },
                postmanApiKey = stored.postmanApiKey.ifBlank { System.getenv("POSTMAN_API_KEY")?.trim().orEmpty() },
                yapiToken = stored.yapiToken.ifBlank { System.getenv("YAPI_TOKEN")?.trim().orEmpty() },
                apipostToken = stored.apipostToken.ifBlank { System.getenv("APIPOST_TOKEN")?.trim().orEmpty() }
            )
            onLoaded(stored)
        }
    }

    /**
     * Triggers an asynchronous token preload on a pooled background thread so EDT callers
     * can inspect sync availability without ever invoking PasswordSafe synchronously.
     */
    fun preloadTokensAsync(onLoaded: ((PlatformTokens) -> Unit)? = null) {
        AppExecutorUtil.getAppExecutorService().execute {
            if (project.isDisposed) return@execute
            val tokens = loadTokens()
            onLoaded?.invoke(tokens)
        }
    }

    private fun resolveTokensForCurrentThread(): PlatformTokens {
        val app = ApplicationManager.getApplication()
        if (app != null && app.isDispatchThread) {
            val cached = cachedTokens
            if (cached != null) return cached
            if (!tokenPreloadScheduled) {
                tokenPreloadScheduled = true
                preloadTokensAsync()
            }
            return PlatformTokens(
                apifoxToken = System.getenv("APIFOX_ACCESS_TOKEN")?.trim().orEmpty(),
                postmanApiKey = System.getenv("POSTMAN_API_KEY")?.trim().orEmpty(),
                yapiToken = System.getenv("YAPI_TOKEN")?.trim().orEmpty(),
                apipostToken = System.getenv("APIPOST_TOKEN")?.trim().orEmpty()
            )
        }
        return loadTokens()
    }

    fun isDocSourceConfigured(projectBasePath: String? = project.basePath): Boolean {
        val tokens = resolveTokensForCurrentThread()
        return isDocSourceConfigured(
            state = myState,
            apifoxToken = tokens.apifoxToken,
            projectBasePath = projectBasePath,
            postmanApiKey = tokens.postmanApiKey,
            yapiToken = tokens.yapiToken,
            apipostToken = tokens.apipostToken
        )
    }

    fun isSyncTargetConfigured(projectBasePath: String? = project.basePath): Boolean {
        val tokens = resolveTokensForCurrentThread()
        return isSyncTargetConfigured(
            state = myState,
            apifoxToken = tokens.apifoxToken,
            projectBasePath = projectBasePath,
            postmanApiKey = tokens.postmanApiKey,
            yapiToken = tokens.yapiToken,
            apipostToken = tokens.apipostToken
        )
    }

    fun syncDisabledReason(projectBasePath: String? = project.basePath): String? {
        val tokens = resolveTokensForCurrentThread()
        return syncDisabledReason(
            state = myState,
            apifoxToken = tokens.apifoxToken,
            projectBasePath = projectBasePath,
            postmanApiKey = tokens.postmanApiKey,
            yapiToken = tokens.yapiToken,
            apipostToken = tokens.apipostToken
        )
    }

    fun isApifoxSyncConfigured(projectBasePath: String? = project.basePath): Boolean {
        val tokens = resolveTokensForCurrentThread()
        return isApifoxSyncConfigured(myState, tokens.apifoxToken, projectBasePath)
    }

    fun resolveTarget(moduleName: String?, relativeFilePath: String?): ResolvedTarget =
        resolveTarget(myState, moduleName, relativeFilePath)

    private fun credentialAttributes(keyPrefix: String): CredentialAttributes =
        CredentialAttributes(generateServiceName("DocSync", "$keyPrefix:${project.basePath ?: project.name}"))

    private fun readStoredPasswordOnly(keyPrefix: String): String =
        PasswordSafe.instance.getPassword(credentialAttributes(keyPrefix))?.trim().orEmpty()

    private fun readPasswordOrEnv(keyPrefix: String, envVar: String): String {
        val stored = readStoredPasswordOnly(keyPrefix)
        if (stored.isNotEmpty()) return stored
        return System.getenv(envVar)?.trim().orEmpty()
    }

    private fun writePassword(keyPrefix: String, userName: String, secret: String) {
        val attrs = credentialAttributes(keyPrefix)
        if (secret.isBlank()) {
            PasswordSafe.instance.set(attrs, null)
        } else {
            PasswordSafe.instance.set(attrs, Credentials(userName, secret.trim()))
        }
    }

    fun getApifoxToken(): String = readPasswordOrEnv("ApifoxToken", "APIFOX_ACCESS_TOKEN")

    fun setApifoxToken(token: String) {
        writePassword("ApifoxToken", "apifox", token)
        val trimmed = token.trim().ifBlank { System.getenv("APIFOX_ACCESS_TOKEN")?.trim().orEmpty() }
        cachedTokens = (cachedTokens ?: PlatformTokens()).copy(apifoxToken = trimmed)
    }

    fun getPostmanApiKey(): String = readPasswordOrEnv("PostmanApiKey", "POSTMAN_API_KEY")

    fun setPostmanApiKey(apiKey: String) {
        writePassword("PostmanApiKey", "postman", apiKey)
        val trimmed = apiKey.trim().ifBlank { System.getenv("POSTMAN_API_KEY")?.trim().orEmpty() }
        cachedTokens = (cachedTokens ?: PlatformTokens()).copy(postmanApiKey = trimmed)
    }

    fun getYapiToken(): String = readPasswordOrEnv("YapiToken", "YAPI_TOKEN")

    fun setYapiToken(token: String) {
        writePassword("YapiToken", "yapi", token)
        val trimmed = token.trim().ifBlank { System.getenv("YAPI_TOKEN")?.trim().orEmpty() }
        cachedTokens = (cachedTokens ?: PlatformTokens()).copy(yapiToken = trimmed)
    }

    fun getApipostToken(): String = readPasswordOrEnv("ApipostToken", "APIPOST_TOKEN")

    fun setApipostToken(token: String) {
        writePassword("ApipostToken", "apipost", token)
        val trimmed = token.trim().ifBlank { System.getenv("APIPOST_TOKEN")?.trim().orEmpty() }
        cachedTokens = (cachedTokens ?: PlatformTokens()).copy(apipostToken = trimmed)
    }

    companion object {
        private val VALID_DOC_SOURCE_TYPES = setOf(
            "apifox", "postman", "yapi", "apipost", "spec", "spec_url", "config"
        )
        private val RC_SPEC_REGEX = Regex("""^\s*spec\s*:\s*(.+)$""")
        private val RC_SPEC_URL_REGEX = Regex("""^\s*spec_url\s*:\s*(.+)$""")
        private val RC_APIFOX_PROJECT_REGEX = Regex("""^\s*apifox_project\s*:\s*(.+)$""")
        private val RC_POSTMAN_COLLECTION_REGEX = Regex("""^\s*postman_collection\s*:\s*(.+)$""")
        private val RC_YAPI_URL_REGEX = Regex("""^\s*yapi_url\s*:\s*(.+)$""")
        private val RC_APIPOST_PROJECT_REGEX = Regex("""^\s*apipost_project\s*:\s*(.+)$""")

        fun getInstance(project: Project): DocSyncSettings =
            project.getService(DocSyncSettings::class.java)

        fun resolveTarget(state: State, moduleName: String?, relativeFilePath: String?): ResolvedTarget {
            val normMod = moduleName?.trim().orEmpty()
            val normPath = relativeFilePath?.replace('\\', '/')?.trimStart('/')?.trim().orEmpty()

            val validRules = state.moduleMappings.filter { it.moduleOrPath.isNotBlank() }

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
                    srcDir = matched.srcDirOverride.trim().ifBlank { state.srcDir },
                    apifoxModuleId = matched.apifoxModuleId.trim(),
                    apifoxTargetFolderId = matched.apifoxTargetFolderId.trim(),
                    matchedRule = matched.moduleOrPath.trim()
                )
            } else {
                ResolvedTarget(
                    srcDir = state.srcDir,
                    apifoxModuleId = "",
                    apifoxTargetFolderId = "",
                    matchedRule = null
                )
            }
        }

        fun effectiveDocSourceType(state: State): String {
            val explicit = state.docSourceType.trim().lowercase()
            if (explicit in VALID_DOC_SOURCE_TYPES) {
                return explicit
            }
            return when {
                state.apifoxProjectId.isNotBlank() -> "apifox"
                state.postmanCollection.isNotBlank() -> "postman"
                state.yapiUrl.isNotBlank() -> "yapi"
                state.apipostProjectId.isNotBlank() -> "apipost"
                state.specPath.isNotBlank() -> "spec"
                state.specUrl.isNotBlank() -> "spec_url"
                else -> "apifox"
            }
        }

        /**
         * Resolves the effective CLI doc source mode, falling back to "config" when no explicit
         * platform is configured in plugin settings and a project .docsyncrc.yaml/.yml exists.
         */
        fun effectiveCliSourceType(state: State, projectBasePath: String?): String {
            val explicit = state.docSourceType.trim().lowercase()
            if (explicit in VALID_DOC_SOURCE_TYPES) {
                return explicit
            }
            if (!hasAnyExplicitSourceField(state) && findRcFile(projectBasePath) != null) {
                return "config"
            }
            return effectiveDocSourceType(state)
        }

        fun activePlatformKey(state: State, projectBasePath: String?): String {
            val explicit = state.docSourceType.trim().lowercase()
            val effective = effectiveDocSourceType(state)
            if (effective == "config" || (explicit.isBlank() && !hasAnyExplicitSourceField(state))) {
                val rcFile = findRcFile(projectBasePath)
                if (rcFile != null) {
                    val rc = parseRcDocSources(rcFile)
                    return when {
                        rc.apifoxProject.isNotBlank() -> "apifox"
                        rc.postmanCollection.isNotBlank() -> "postman"
                        rc.yapiUrl.isNotBlank() -> "yapi"
                        rc.apipostProject.isNotBlank() -> "apipost"
                        rc.spec.isNotBlank() -> "spec"
                        rc.specUrl.isNotBlank() -> "spec_url"
                        else -> "config"
                    }
                }
                return if (effective == "config") "config" else "apifox"
            }
            return effective
        }

        fun platformDisplayName(platformKey: String): String = when (platformKey.trim().lowercase()) {
            "apifox" -> "Apifox"
            "postman" -> "Postman"
            "yapi" -> "YApi"
            "apipost" -> "ApiPost"
            "spec" -> "本地 OpenAPI"
            "spec_url" -> "远程 OpenAPI URL"
            else -> "目标文档平台"
        }

        fun activePlatformDisplayName(state: State, projectBasePath: String?): String =
            platformDisplayName(activePlatformKey(state, projectBasePath))

        fun isDocSourceConfigured(
            state: State,
            apifoxToken: String = "",
            projectBasePath: String? = null,
            postmanApiKey: String = "",
            yapiToken: String = "",
            apipostToken: String = ""
        ): Boolean {
            val explicit = state.docSourceType.trim().lowercase()
            return when (effectiveDocSourceType(state)) {
                "apifox" -> {
                    if (state.apifoxProjectId.isNotBlank() && apifoxToken.isNotBlank()) {
                        true
                    } else if (explicit.isBlank() && !hasAnyExplicitSourceField(state)) {
                        hasValidDocSourceInRcFile(projectBasePath, apifoxToken, postmanApiKey, yapiToken, apipostToken)
                    } else {
                        false
                    }
                }
                "postman" -> isPostmanCollectionConfigured(state.postmanCollection, postmanApiKey, projectBasePath)
                "yapi" -> state.yapiUrl.isNotBlank() && yapiToken.isNotBlank()
                "apipost" -> state.apipostProjectId.isNotBlank() && apipostToken.isNotBlank()
                "spec" -> isExistingLocalFile(state.specPath, projectBasePath)
                "spec_url" -> state.specUrl.isNotBlank()
                "config" -> hasValidDocSourceInRcFile(projectBasePath, apifoxToken, postmanApiKey, yapiToken, apipostToken)
                else -> hasValidDocSourceInRcFile(projectBasePath, apifoxToken, postmanApiKey, yapiToken, apipostToken)
            }
        }

        fun isSyncTargetConfigured(
            state: State,
            apifoxToken: String = "",
            projectBasePath: String? = null,
            postmanApiKey: String = "",
            yapiToken: String = "",
            apipostToken: String = ""
        ): Boolean {
            val explicit = state.docSourceType.trim().lowercase()
            return when (effectiveDocSourceType(state)) {
                "apifox" -> {
                    if (state.apifoxProjectId.isNotBlank() && apifoxToken.isNotBlank()) {
                        true
                    } else if (explicit.isBlank() && !hasAnyExplicitSourceField(state)) {
                        hasSyncableDocSourceInRcFile(projectBasePath, apifoxToken, postmanApiKey, yapiToken, apipostToken)
                    } else {
                        false
                    }
                }
                "postman" -> isPostmanCollectionConfigured(state.postmanCollection, postmanApiKey, projectBasePath)
                "yapi" -> state.yapiUrl.isNotBlank() && yapiToken.isNotBlank()
                "apipost" -> state.apipostProjectId.isNotBlank() && apipostToken.isNotBlank()
                "spec" -> isExistingLocalFile(state.specPath, projectBasePath)
                "spec_url" -> false
                "config" -> hasSyncableDocSourceInRcFile(projectBasePath, apifoxToken, postmanApiKey, yapiToken, apipostToken)
                else -> hasSyncableDocSourceInRcFile(projectBasePath, apifoxToken, postmanApiKey, yapiToken, apipostToken)
            }
        }

        fun syncDisabledReason(
            state: State,
            apifoxToken: String = "",
            projectBasePath: String? = null,
            postmanApiKey: String = "",
            yapiToken: String = "",
            apipostToken: String = ""
        ): String? {
            if (isSyncTargetConfigured(state, apifoxToken, projectBasePath, postmanApiKey, yapiToken, apipostToken)) {
                return null
            }
            val activeKey = activePlatformKey(state, projectBasePath)
            val effective = effectiveDocSourceType(state)
            if (activeKey == "spec_url") {
                return "当前文档源为只读远程 OpenAPI URL，不支持直接回写同步，请使用「预览补丁」或切换至可写文档平台"
            }
            if (effective == "config") {
                return when (activeKey) {
                    "apifox" -> "项目 .docsyncrc.yaml 已配置 Apifox，但缺少 Access Token（请在设置或环境变量 APIFOX_ACCESS_TOKEN 中配置）"
                    "postman" -> "项目 .docsyncrc.yaml 已配置 Postman Collection，但本地文件不存在或缺少 POSTMAN_API_KEY"
                    "yapi" -> "项目 .docsyncrc.yaml 已配置 YApi，但缺少项目 Token（请在设置或环境变量 YAPI_TOKEN 中配置）"
                    "apipost" -> "项目 .docsyncrc.yaml 已配置 ApiPost，但缺少 OpenAPI Token（请在设置或环境变量 APIPOST_TOKEN 中配置）"
                    "spec" -> "项目 .docsyncrc.yaml 中的本地 OpenAPI 文件不存在，无法执行原位同步"
                    else -> "未在项目 .docsyncrc.yaml 中检测到可同步的文档平台配置"
                }
            }
            return when (effective) {
                "apifox" -> "未配置 Apifox 项目 ID 或 Access Token，请先在 Settings → Tools → DocSync 中配置"
                "postman" -> {
                    val col = state.postmanCollection.trim()
                    when {
                        col.isEmpty() -> "未配置 Postman Collection 文件路径或远程 UID，请先在 Settings → Tools → DocSync 中配置"
                        isLocalPostmanCollectionPath(col, projectBasePath) ->
                            "本地 Postman Collection 文件不存在：$col"
                        else -> "远程 Postman Collection 需要配置 API Key（或环境变量 POSTMAN_API_KEY）"
                    }
                }
                "yapi" -> "未配置 YApi 服务地址或项目 Token，请先在 Settings → Tools → DocSync 中配置"
                "apipost" -> "未配置 ApiPost 项目 ID 或 OpenAPI Token，请先在 Settings → Tools → DocSync 中配置"
                "spec" -> "本地 OpenAPI 文件不存在或未配置，请先在 Settings → Tools → DocSync 中配置"
                else -> "未配置可同步的文档平台，请先在 Settings → Tools → DocSync 中配置"
            }
        }

        fun isApifoxSyncConfigured(state: State, apifoxToken: String, projectBasePath: String?): Boolean {
            if (apifoxToken.isBlank()) return false
            if (state.apifoxProjectId.isNotBlank()) return true
            val rcFile = findRcFile(projectBasePath) ?: return false
            return parseRcDocSources(rcFile).apifoxProject.isNotBlank()
        }

        fun isLocalPostmanCollectionPath(collection: String, projectBasePath: String?): Boolean {
            val trimmed = collection.trim()
            if (trimmed.isEmpty()) return false
            if (trimmed.lowercase().endsWith(".json")) return true
            if (trimmed.contains('/') || trimmed.contains('\\')) return true
            return isExistingLocalFile(trimmed, projectBasePath)
        }

        private fun isPostmanCollectionConfigured(
            collection: String,
            postmanApiKey: String,
            projectBasePath: String?
        ): Boolean {
            val trimmed = collection.trim()
            if (trimmed.isEmpty()) return false
            if (isExistingLocalFile(trimmed, projectBasePath)) return true
            if (isLocalPostmanCollectionPath(trimmed, projectBasePath)) return false
            return postmanApiKey.isNotBlank()
        }

        private fun hasAnyExplicitSourceField(state: State): Boolean =
            state.apifoxProjectId.isNotBlank() ||
                state.postmanCollection.isNotBlank() ||
                state.yapiUrl.isNotBlank() ||
                state.apipostProjectId.isNotBlank() ||
                state.specPath.isNotBlank() ||
                state.specUrl.isNotBlank()

        data class RcDocSources(
            val spec: String = "",
            val specUrl: String = "",
            val apifoxProject: String = "",
            val postmanCollection: String = "",
            val yapiUrl: String = "",
            val apipostProject: String = ""
        )

        private fun findRcFile(projectBasePath: String?): File? {
            if (projectBasePath.isNullOrBlank()) return null
            val yaml = File(projectBasePath, ".docsyncrc.yaml")
            if (yaml.isFile) return yaml
            val yml = File(projectBasePath, ".docsyncrc.yml")
            if (yml.isFile) return yml
            return null
        }

        private fun hasValidDocSourceInRcFile(
            projectBasePath: String?,
            apifoxToken: String,
            postmanApiKey: String,
            yapiToken: String,
            apipostToken: String
        ): Boolean {
            val rcFile = findRcFile(projectBasePath) ?: return false
            val sources = parseRcDocSources(rcFile)
            if (sources.spec.isNotBlank() && isExistingLocalFile(sources.spec, projectBasePath)) return true
            if (sources.specUrl.isNotBlank()) return true
            if (sources.apifoxProject.isNotBlank() && apifoxToken.isNotBlank()) return true
            if (sources.postmanCollection.isNotBlank() &&
                isPostmanCollectionConfigured(sources.postmanCollection, postmanApiKey, projectBasePath)
            ) return true
            if (sources.yapiUrl.isNotBlank() && yapiToken.isNotBlank()) return true
            if (sources.apipostProject.isNotBlank() && apipostToken.isNotBlank()) return true
            return false
        }

        private fun hasSyncableDocSourceInRcFile(
            projectBasePath: String?,
            apifoxToken: String,
            postmanApiKey: String,
            yapiToken: String,
            apipostToken: String
        ): Boolean {
            val rcFile = findRcFile(projectBasePath) ?: return false
            val sources = parseRcDocSources(rcFile)
            if (sources.apifoxProject.isNotBlank() && apifoxToken.isNotBlank()) return true
            if (sources.postmanCollection.isNotBlank() &&
                isPostmanCollectionConfigured(sources.postmanCollection, postmanApiKey, projectBasePath)
            ) return true
            if (sources.yapiUrl.isNotBlank() && yapiToken.isNotBlank()) return true
            if (sources.apipostProject.isNotBlank() && apipostToken.isNotBlank()) return true
            if (sources.spec.isNotBlank() && isExistingLocalFile(sources.spec, projectBasePath)) return true
            return false
        }

        internal fun parseRcDocSources(rcFile: File): RcDocSources {
            var spec = ""
            var specUrl = ""
            var apifoxProject = ""
            var postmanCollection = ""
            var yapiUrl = ""
            var apipostProject = ""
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
                    RC_POSTMAN_COLLECTION_REGEX.matchEntire(rawLine)?.let {
                        val v = cleanYamlValue(it.groupValues[1])
                        if (v.isNotEmpty()) postmanCollection = v
                    }
                    RC_YAPI_URL_REGEX.matchEntire(rawLine)?.let {
                        val v = cleanYamlValue(it.groupValues[1])
                        if (v.isNotEmpty()) yapiUrl = v
                    }
                    RC_APIPOST_PROJECT_REGEX.matchEntire(rawLine)?.let {
                        val v = cleanYamlValue(it.groupValues[1])
                        if (v.isNotEmpty()) apipostProject = v
                    }
                }
            } catch (_: Exception) {
                return RcDocSources()
            }
            return RcDocSources(
                spec = spec,
                specUrl = specUrl,
                apifoxProject = apifoxProject,
                postmanCollection = postmanCollection,
                yapiUrl = yapiUrl,
                apipostProject = apipostProject
            )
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

        fun isExistingLocalFile(specPath: String, projectBasePath: String?): Boolean {
            val trimmed = specPath.trim()
            if (trimmed.isEmpty()) return false
            val f = File(trimmed)
            val resolved = if (f.isAbsolute || projectBasePath.isNullOrBlank()) f else File(projectBasePath, trimmed)
            return resolved.isFile
        }
    }
}
