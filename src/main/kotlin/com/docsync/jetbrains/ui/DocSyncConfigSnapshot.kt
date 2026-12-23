package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.CliResult
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import java.io.File
import java.security.MessageDigest

/**
 * Immutable snapshot of effective plugin settings and .docsyncrc.yaml/.yml content hash
 * captured off EDT at scan / preview start, used to guarantee that subsequent writes
 * execute against the exact same target and configuration.
 */
data class DocSyncConfigSnapshot(
    val stateSnapshot: DocSyncSettings.State,
    val stateFingerprint: String,
    val effectiveFingerprint: String?,
    val rcReadable: Boolean = true
) {
    val isVerified: Boolean
        get() = rcReadable && !effectiveFingerprint.isNullOrBlank()
}

sealed class SyncGuardVerdict {
    data class Allowed(val stateSnapshot: DocSyncSettings.State) : SyncGuardVerdict()
    data class Aborted(val reason: String) : SyncGuardVerdict()
}

data class GuardedGroupWriteResult<T>(
    val completedGroups: List<T>,
    val abortedReason: String? = null,
    val canceled: Boolean = false,
    val failedGroup: Pair<T, CliResult>? = null
)

object ConfigSyncGuard {

    fun captureOffEdt(
        state: DocSyncSettings.State,
        projectBasePath: String?
    ): DocSyncConfigSnapshot {
        val copy = state.deepCopy()
        val stateFp = DocSyncUiHelpers.computeStateFingerprint(copy)
        val rcFile = findRcFile(projectBasePath)
        if (rcFile == null) {
            return DocSyncConfigSnapshot(
                stateSnapshot = copy,
                stateFingerprint = stateFp,
                effectiveFingerprint = "$stateFp||rc=no-rc",
                rcReadable = true
            )
        }
        if (!rcFile.isFile || !rcFile.canRead()) {
            return DocSyncConfigSnapshot(
                stateSnapshot = copy,
                stateFingerprint = stateFp,
                effectiveFingerprint = null,
                rcReadable = false
            )
        }
        return try {
            val bytes = rcFile.readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val hex = digest.joinToString("") { "%02x".format(it) }
            DocSyncConfigSnapshot(
                stateSnapshot = copy,
                stateFingerprint = stateFp,
                effectiveFingerprint = "$stateFp||rc=${rcFile.name}:${bytes.size}:$hex",
                rcReadable = true
            )
        } catch (_: Exception) {
            DocSyncConfigSnapshot(
                stateSnapshot = copy,
                stateFingerprint = stateFp,
                effectiveFingerprint = null,
                rcReadable = false
            )
        }
    }

    fun verifyAgainstLive(
        expected: DocSyncConfigSnapshot?,
        liveState: DocSyncSettings.State,
        projectBasePath: String?
    ): SyncGuardVerdict {
        if (expected == null || !expected.isVerified) {
            return SyncGuardVerdict.Aborted("缺少有效的原始配置快照或项目配置文件不可读，已中止同步，请重新扫描或预览")
        }
        val live = captureOffEdt(liveState, projectBasePath)
        if (!live.isVerified) {
            return SyncGuardVerdict.Aborted("当前项目配置文件不可读，无法确认同步目标一致性，已中止同步")
        }
        if (live.stateFingerprint != expected.stateFingerprint) {
            return SyncGuardVerdict.Aborted("插件文档源或模块映射配置已变更，已中止同步，请重新扫描或预览")
        }
        if (live.effectiveFingerprint != expected.effectiveFingerprint) {
            return SyncGuardVerdict.Aborted("项目 .docsyncrc.yaml 配置已变更，已中止同步，请重新扫描或预览")
        }
        return SyncGuardVerdict.Allowed(expected.stateSnapshot)
    }

    /**
     * Executes a single guarded write off EDT. Verifies expected snapshot against live state + rc
     * before invoking writer and provides a preExecCheck callback so callers (e.g. DocSyncCliRunner)
     * can re-verify right before launching the CLI process.
     */
    fun executeGuardedWrite(
        expected: DocSyncConfigSnapshot?,
        liveStateProvider: () -> DocSyncSettings.State,
        projectBasePath: String?,
        writer: (confirmedState: DocSyncSettings.State, preExecCheck: () -> String?) -> CliResult
    ): Pair<SyncGuardVerdict, CliResult?> {
        val verdict = verifyAgainstLive(expected, liveStateProvider(), projectBasePath)
        if (verdict is SyncGuardVerdict.Aborted) {
            return verdict to null
        }
        val confirmedState = (verdict as SyncGuardVerdict.Allowed).stateSnapshot
        val preExecCheck: () -> String? = {
            when (val recheck = verifyAgainstLive(expected, liveStateProvider(), projectBasePath)) {
                is SyncGuardVerdict.Allowed -> null
                is SyncGuardVerdict.Aborted -> recheck.reason
            }
        }
        val result = writer(confirmedState, preExecCheck)
        if (result.exitCode == DocSyncCliRunner.EXIT_CODE_CONFIG_CHANGED) {
            val reason = result.stderr.ifBlank { "配置或 .docsyncrc.yaml 已变更，已中止同步" }
            return SyncGuardVerdict.Aborted(reason) to result
        }
        return verdict to result
    }

    /**
     * Executes multi-group writes sequentially, re-verifying config + rc before EVERY group
     * and right before each group's CLI execution. Stops immediately if config/rc changes mid-way.
     */
    fun <T> executeGuardedGroupWrites(
        expected: DocSyncConfigSnapshot?,
        groups: List<T>,
        liveStateProvider: () -> DocSyncSettings.State,
        projectBasePath: String?,
        isCanceled: () -> Boolean = { false },
        writeGroup: (group: T, index: Int, confirmedState: DocSyncSettings.State, preExecCheck: () -> String?) -> CliResult
    ): GuardedGroupWriteResult<T> {
        val completed = mutableListOf<T>()
        for ((idx, group) in groups.withIndex()) {
            if (isCanceled()) {
                return GuardedGroupWriteResult(completedGroups = completed, canceled = true)
            }
            val (verdict, res) = executeGuardedWrite(
                expected = expected,
                liveStateProvider = liveStateProvider,
                projectBasePath = projectBasePath
            ) { confirmedState, preExecCheck ->
                writeGroup(group, idx, confirmedState, preExecCheck)
            }
            if (verdict is SyncGuardVerdict.Aborted) {
                return GuardedGroupWriteResult(completedGroups = completed, abortedReason = verdict.reason)
            }
            if (res == null || isCanceled() || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                return GuardedGroupWriteResult(completedGroups = completed, canceled = true)
            }
            if (res.exitCode != 0) {
                return GuardedGroupWriteResult(completedGroups = completed, failedGroup = group to res)
            }
            completed.add(group)
        }
        return GuardedGroupWriteResult(completedGroups = completed)
    }

    private fun findRcFile(projectBasePath: String?): File? {
        if (projectBasePath.isNullOrBlank()) return null
        val yaml = File(projectBasePath, ".docsyncrc.yaml")
        if (yaml.isFile || yaml.exists()) return yaml
        val yml = File(projectBasePath, ".docsyncrc.yml")
        if (yml.isFile || yml.exists()) return yml
        return null
    }
}

/**
 * Shared editor preview + guarded confirm-sync flow for Spring Gutter, MultiLang Gutter, and Drift Annotator QuickFix.
 */
object EditorPreviewSyncSupport {

    fun previewAndGuardedSync(
        project: Project,
        endpointKey: String,
        sourceFile: String?,
        moduleName: String?,
        relativeFilePath: String?
    ) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val settings = DocSyncSettings.getInstance(project)

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在生成 $endpointKey OpenAPI 补丁...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                if (indicator.isCanceled) return

                val snapshot = ConfigSyncGuard.captureOffEdt(settings.state, project.basePath)
                if (!snapshot.isVerified) {
                    ApplicationManager.getApplication().invokeLater {
                        if (!project.isDisposed) {
                            notifyWarning(project, "DocSync 预览中止", "项目配置文件不可读，无法确认当前目标配置。")
                        }
                    }
                    return
                }

                val resolvedTarget = DocSyncSettings.resolveTarget(snapshot.stateSnapshot, moduleName, relativeFilePath)
                val canSyncAtPreview = settings.isSyncTargetConfigured(project.basePath)
                val res = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = endpointKey,
                    syncTarget = false,
                    target = resolvedTarget,
                    fileFilter = sourceFile,
                    indicator = indicator,
                    stateOverride = snapshot.stateSnapshot
                )
                if (indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                    return
                }

                val preShowVerdict = ConfigSyncGuard.verifyAgainstLive(snapshot, settings.state, project.basePath)
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    if (preShowVerdict is SyncGuardVerdict.Aborted) {
                        notifyWarning(project, "DocSync 预览已失效", preShowVerdict.reason)
                        return@invokeLater
                    }
                    if (res.exitCode != 0) {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 生成补丁失败", res)
                        return@invokeLater
                    }
                    val titleLabel = endpointKey + (resolvedTarget.matchedRule?.let { " [$it]" }.orEmpty())
                    PatchPreviewDialog(
                        project = project,
                        titleLabel = titleLabel,
                        patchJson = res.stdout,
                        onConfirmSync = if (canSyncAtPreview) {
                            {
                                runGuardedSingleSync(
                                    project = project,
                                    endpointKey = endpointKey,
                                    target = resolvedTarget,
                                    sourceFile = sourceFile,
                                    snapshot = snapshot
                                )
                            }
                        } else {
                            null
                        },
                        target = resolvedTarget,
                        expectedEndpoints = listOf(endpointKey),
                        stateSnapshot = snapshot.stateSnapshot
                    ).show()
                }
            }
        })
    }

    private fun runGuardedSingleSync(
        project: Project,
        endpointKey: String,
        target: ResolvedTarget,
        sourceFile: String?,
        snapshot: DocSyncConfigSnapshot
    ) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val settings = DocSyncSettings.getInstance(project)
        val platformName = DocSyncSettings.activePlatformDisplayName(snapshot.stateSnapshot, project.basePath)
        val ruleTag = target.matchedRule?.let { "（模块映射: $it）" }.orEmpty()

        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 正在同步 $endpointKey 到 $platformName$ruleTag...",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                indicator.text = "正在校验配置并增量同步 $endpointKey 到 $platformName$ruleTag..."
                val (verdict, res) = ConfigSyncGuard.executeGuardedWrite(
                    expected = snapshot,
                    liveStateProvider = { settings.state },
                    projectBasePath = project.basePath
                ) { confirmedState, preExecCheck ->
                    DocSyncCliRunner.runPatch(
                        project = project,
                        endpointFilter = endpointKey,
                        syncTarget = true,
                        dryRun = false,
                        target = target,
                        fileFilter = sourceFile,
                        indicator = indicator,
                        stateOverride = confirmedState,
                        preExecCheck = preExecCheck
                    )
                }

                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    if (verdict is SyncGuardVerdict.Aborted) {
                        notifyWarning(project, "DocSync 同步已中止", "${verdict.reason}（请重新预览后再同步）")
                        DocSyncToolWindowFactory.appendOutput(
                            project,
                            "[SYNC ABORTED] $endpointKey$ruleTag: ${verdict.reason}\n",
                            highlightLogTab = true
                        )
                        return@invokeLater
                    }
                    if (res == null || indicator.isCanceled || res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED) {
                        return@invokeLater
                    }
                    if (res.exitCode == 0) {
                        val detail = res.stderr.ifBlank { "已安全增量同步 $endpointKey$ruleTag 到 $platformName。" }
                        DocSyncPlatformSupport.notifyInfo(project, "DocSync 同步成功", detail)
                        DocSyncToolWindowFactory.appendOutput(
                            project,
                            "[SYNC OK] $endpointKey$ruleTag → $platformName\n$detail\n"
                        )
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 同步失败", res)
                        val err = res.stderr.ifBlank { res.stdout }
                        DocSyncToolWindowFactory.appendOutput(
                            project,
                            "[SYNC FAILED] $endpointKey$ruleTag\n$err\n",
                            highlightLogTab = true
                        )
                    }
                }
            }
        })
    }

    private fun notifyWarning(project: Project, title: String, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification(title, content, NotificationType.WARNING)
            .notify(project)
    }
}
