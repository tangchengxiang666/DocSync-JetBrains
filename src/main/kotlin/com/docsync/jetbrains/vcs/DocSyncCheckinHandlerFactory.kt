package com.docsync.jetbrains.vcs

import com.docsync.jetbrains.cli.CliResult
import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.DriftReport
import com.docsync.jetbrains.cli.DriftReportParser
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.docsync.jetbrains.ui.ConfigSyncGuard
import com.docsync.jetbrains.ui.DocSyncConfigSnapshot
import com.docsync.jetbrains.ui.DocSyncPlatformSupport
import com.docsync.jetbrains.ui.DocSyncToolWindowFactory
import com.intellij.notification.NotificationAction
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.vcs.CheckinProjectPanel
import com.intellij.openapi.vcs.changes.CommitContext
import com.intellij.openapi.vcs.changes.CommitExecutor
import com.intellij.openapi.vcs.changes.ui.BooleanCommitOption
import com.intellij.openapi.vcs.checkin.CheckinHandler
import com.intellij.openapi.vcs.checkin.CheckinHandlerFactory
import com.intellij.openapi.vcs.ui.RefreshableOnComponent
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.PairConsumer
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class DocSyncCheckinHandlerFactory : CheckinHandlerFactory() {

    override fun createHandler(panel: CheckinProjectPanel, commitContext: CommitContext): CheckinHandler {
        return DocSyncCheckinHandler(panel)
    }
}

private class DocSyncCheckinHandler(
    private val panel: CheckinProjectPanel
) : CheckinHandler() {

    private val project: Project = panel.project

    override fun getBeforeCheckinConfigurationPanel(): RefreshableOnComponent {
        val label = if (useChineseUi()) {
            "提交前使用 DocSync 检测 API 契约漂移 (Check API Drift)"
        } else {
            "Check API drift with DocSync"
        }
        return BooleanCommitOption.create(
            project,
            this,
            false,
            label,
            { DocSyncSettings.getInstance(project).state.checkBeforeCommit },
            { DocSyncSettings.getInstance(project).state.checkBeforeCommit = it }
        )
    }

    override fun beforeCheckin(
        executor: CommitExecutor?,
        additionalDataConsumer: PairConsumer<Any, Any>
    ): ReturnResult {
        val settings = DocSyncSettings.getInstance(project)

        // 1. Fast 0ms in-memory bypass checks (never touch PasswordSafe or disk on EDT)
        if (!settings.state.checkBeforeCommit) {
            return ReturnResult.COMMIT
        }
        if (isNonLocalPatchExecutor(executor)) {
            return ReturnResult.COMMIT
        }

        val candidateFiles = CommitFileFilter.collectCandidateBackendFiles(panel)
        if (candidateFiles.isEmpty()) {
            return ReturnResult.COMMIT
        }

        // 2. Flush open editor buffers on EDT before invoking CLI and deep-copy immutable settings snapshot
        FileDocumentManager.getInstance().saveAllDocuments()
        val stateSnapshot = settings.state.deepCopy()

        // 3. Resolve per-file target grouping inside a ReadAction using the same snapshot
        val groupedFiles = ReadAction.compute<Map<ResolvedTarget, List<File>>, RuntimeException> {
            resolveTargetGroups(candidateFiles, stateSnapshot)
        }
        if (groupedFiles.isEmpty()) {
            return ReturnResult.COMMIT
        }

        // 4. Capture full snapshot (state + .docsyncrc.yaml SHA-256) and run incremental CLI scan off EDT
        val outcome = try {
            ProgressManager.getInstance().run(
                object : Task.WithResult<CommitCheckOutcome, Exception>(
                    project,
                    "DocSync: 正在增量检测待提交文件的 API 契约漂移...",
                    true
                ) {
                    override fun compute(indicator: ProgressIndicator): CommitCheckOutcome {
                        if (indicator.isCanceled) {
                            return CommitCheckOutcome.Canceled
                        }
                        val configSnapshot = ConfigSyncGuard.captureOffEdt(stateSnapshot, project.basePath)
                        val tokens = settings.loadTokens()
                        if (!DocSyncSettings.isDocSourceConfigured(
                                state = configSnapshot.stateSnapshot,
                                apifoxToken = tokens.apifoxToken,
                                projectBasePath = project.basePath,
                                postmanApiKey = tokens.postmanApiKey,
                                yapiToken = tokens.yapiToken,
                                apipostToken = tokens.apipostToken
                            )
                        ) {
                            return CommitCheckOutcome.NotConfigured
                        }
                        val syncTargetConfigured = DocSyncSettings.isSyncTargetConfigured(
                            state = configSnapshot.stateSnapshot,
                            apifoxToken = tokens.apifoxToken,
                            projectBasePath = project.basePath,
                            postmanApiKey = tokens.postmanApiKey,
                            yapiToken = tokens.yapiToken,
                            apipostToken = tokens.apipostToken
                        )
                        val disabledReason = DocSyncSettings.syncDisabledReason(
                            state = configSnapshot.stateSnapshot,
                            apifoxToken = tokens.apifoxToken,
                            projectBasePath = project.basePath,
                            postmanApiKey = tokens.postmanApiKey,
                            yapiToken = tokens.yapiToken,
                            apipostToken = tokens.apipostToken
                        )
                        val platformName = DocSyncSettings.activePlatformDisplayName(
                            configSnapshot.stateSnapshot,
                            project.basePath
                        )
                        return runIncrementalCheck(
                            groupedFiles = groupedFiles,
                            configSnapshot = configSnapshot,
                            syncTargetConfigured = syncTargetConfigured,
                            syncDisabledReason = disabledReason,
                            platformName = platformName,
                            indicator = indicator
                        )
                    }
                }
            )
        } catch (_: ProcessCanceledException) {
            return ReturnResult.CANCEL
        } catch (e: Exception) {
            LOG.warn("DocSync beforeCheckin incremental check failed unexpectedly", e)
            return ReturnResult.COMMIT
        }

        return when (outcome) {
            is CommitCheckOutcome.NotConfigured -> ReturnResult.COMMIT
            is CommitCheckOutcome.Canceled -> ReturnResult.CANCEL
            is CommitCheckOutcome.CliNotInstalled -> {
                if (cliMissingNotifiedProjects.add(project.locationHash)) {
                    DocSyncPlatformSupport.notifyCliError(
                        project,
                        "DocSync CLI 未安装（已放行本次提交）",
                        outcome.result
                    )
                }
                ReturnResult.COMMIT
            }
            is CommitCheckOutcome.CliError -> {
                DocSyncPlatformSupport.notifyCliError(
                    project,
                    "DocSync 提交前检测未完成（已放行本次提交）",
                    outcome.result
                )
                ReturnResult.COMMIT
            }
            is CommitCheckOutcome.Success -> handleCheckReport(
                report = outcome.report,
                rows = outcome.rows,
                configSnapshot = outcome.configSnapshot,
                canSyncTarget = outcome.syncTargetConfigured,
                syncDisabledReason = outcome.syncDisabledReason,
                platformName = outcome.platformName
            )
        }
    }

    private fun handleCheckReport(
        report: DriftReport,
        rows: List<DocSyncToolWindowFactory.ReportRowData>,
        configSnapshot: DocSyncConfigSnapshot,
        canSyncTarget: Boolean,
        syncDisabledReason: String?,
        platformName: String
    ): ReturnResult {
        if (report.breakingCount == 0) {
            if (report.warningCount > 0) {
                val notif = NotificationGroupManager.getInstance()
                    .getNotificationGroup("DocSync Notifications")
                    .createNotification(
                        "DocSync 提交前检测提醒",
                        "本次提交含 ${report.warningCount} 个非破坏性接口变更尚未同步文档，已自动放行提交。",
                        NotificationType.INFORMATION
                    )
                notif.addAction(NotificationAction.createSimple("打开 DocSync 面板") {
                    notif.expire()
                    DocSyncToolWindowFactory.showReport(project, report, rows, " [Commit 门禁]", configSnapshot)
                })
                notif.notify(project)
            }
            return ReturnResult.COMMIT
        }

        val dialog = DocSyncCommitGateDialog(
            project = project,
            report = report,
            canSyncTarget = canSyncTarget,
            syncDisabledReason = syncDisabledReason,
            platformName = platformName
        )
        dialog.show()

        return when (dialog.decision) {
            DocSyncCommitGateDialog.Decision.SYNC_AND_COMMIT ->
                syncDriftedEndpointsAndCommit(rows, platformName, configSnapshot)
            DocSyncCommitGateDialog.Decision.OPEN_TOOL_WINDOW -> {
                DocSyncToolWindowFactory.showReport(project, report, rows, " [Commit 门禁]", configSnapshot)
                ReturnResult.CANCEL
            }
            DocSyncCommitGateDialog.Decision.COMMIT_ANYWAY -> ReturnResult.COMMIT
            DocSyncCommitGateDialog.Decision.CANCEL -> ReturnResult.CANCEL
        }
    }

    private fun syncDriftedEndpointsAndCommit(
        rows: List<DocSyncToolWindowFactory.ReportRowData>,
        platformName: String,
        configSnapshot: DocSyncConfigSnapshot
    ): ReturnResult {
        val syncableRows = rows.filter { !it.drift.isZombie }
        if (syncableRows.isEmpty()) {
            return ReturnResult.COMMIT
        }
        FileDocumentManager.getInstance().saveAllDocuments()
        val settings = DocSyncSettings.getInstance(project)
        val entries = syncableRows.groupBy { it.target }.entries.toList()

        val syncOutcome = try {
            ProgressManager.getInstance().run(
                object : Task.WithResult<SyncOutcome, Exception>(
                    project,
                    "DocSync: 正在同步 ${syncableRows.size} 个接口到 $platformName...",
                    true
                ) {
                    override fun compute(indicator: ProgressIndicator): SyncOutcome {
                        indicator.isIndeterminate = false
                        val details = mutableListOf<String>()
                        val groupResult = ConfigSyncGuard.executeGuardedGroupWrites(
                            expected = configSnapshot,
                            groups = entries,
                            liveStateProvider = { settings.state },
                            projectBasePath = project.basePath,
                            isCanceled = { indicator.isCanceled }
                        ) { entry, idx, confirmedState, preExecCheck ->
                            val (target, targetRows) = entry
                            val label = target?.matchedRule ?: "默认模块"
                            indicator.text = "正在同步模块 (${idx + 1}/${entries.size}): $label (${targetRows.size} 个接口)..."
                            indicator.fraction = idx.toDouble() / entries.size.toDouble()

                            val res = DocSyncCliRunner.runPatchMultiple(
                                project = project,
                                endpointFilters = targetRows.map { it.drift.key },
                                syncTarget = true,
                                dryRun = false,
                                target = target,
                                indicator = indicator,
                                stateOverride = confirmedState,
                                preExecCheck = preExecCheck
                            )
                            if (res.exitCode == 0) {
                                details.add(res.stderr.ifBlank { "[$label] 已同步 ${targetRows.size} 个接口" })
                            }
                            res
                        }
                        indicator.fraction = 1.0
                        val syncedCount = groupResult.completedGroups.sumOf { it.value.size }
                        return when {
                            groupResult.abortedReason != null ->
                                SyncOutcome.AbortedByConfigChange(groupResult.abortedReason, syncedCount)
                            groupResult.canceled -> SyncOutcome.Canceled
                            groupResult.failedGroup != null -> {
                                val (entry, res) = groupResult.failedGroup
                                SyncOutcome.Failed(entry.key?.matchedRule ?: "默认模块", res)
                            }
                            else -> SyncOutcome.Succeeded(syncedCount, details.joinToString("\n"))
                        }
                    }
                }
            )
        } catch (_: ProcessCanceledException) {
            return ReturnResult.CANCEL
        } catch (e: Exception) {
            LOG.warn("DocSync commit gate sync failed unexpectedly", e)
            DocSyncPlatformSupport.notifyCliError(
                project,
                "DocSync 同步失败（已取消提交）",
                CliResult(2, "", e.message ?: e.toString())
            )
            return ReturnResult.CANCEL
        }

        return when (syncOutcome) {
            is SyncOutcome.Succeeded -> {
                DocSyncPlatformSupport.notifyInfo(
                    project,
                    "DocSync 同步成功，正在继续提交",
                    "已增量同步 ${syncOutcome.count} 个接口到 $platformName，本次 Git 提交已自动放行。"
                )
                DocSyncToolWindowFactory.appendOutput(
                    project,
                    "[COMMIT GATE SYNC OK] (${syncOutcome.count} endpoints → $platformName)\n${syncOutcome.detail}\n"
                )
                ReturnResult.COMMIT
            }
            is SyncOutcome.AbortedByConfigChange -> {
                val msg = "${syncOutcome.reason}（已中止提交，已同步 ${syncOutcome.syncedCount} 个接口，请重新触发提交检测）"
                NotificationGroupManager.getInstance()
                    .getNotificationGroup("DocSync Notifications")
                    .createNotification("DocSync 门禁同步已中止（已取消提交）", msg, NotificationType.WARNING)
                    .notify(project)
                DocSyncToolWindowFactory.appendOutput(
                    project,
                    "[COMMIT GATE SYNC ABORTED] $msg\n",
                    highlightLogTab = true
                )
                ReturnResult.CANCEL
            }
            is SyncOutcome.Canceled -> ReturnResult.CANCEL
            is SyncOutcome.Failed -> {
                DocSyncPlatformSupport.notifyCliError(
                    project,
                    "DocSync 同步失败 [${syncOutcome.moduleLabel}]（已取消提交）",
                    syncOutcome.result
                )
                val err = syncOutcome.result.stderr.ifBlank { syncOutcome.result.stdout }
                DocSyncToolWindowFactory.appendOutput(
                    project,
                    "[COMMIT GATE SYNC FAILED] [${syncOutcome.moduleLabel}]\n$err\n",
                    highlightLogTab = true
                )
                ReturnResult.CANCEL
            }
        }
    }

    private fun runIncrementalCheck(
        groupedFiles: Map<ResolvedTarget, List<File>>,
        configSnapshot: DocSyncConfigSnapshot,
        syncTargetConfigured: Boolean,
        syncDisabledReason: String?,
        platformName: String,
        indicator: ProgressIndicator
    ): CommitCheckOutcome {
        indicator.isIndeterminate = groupedFiles.size <= 1
        var totalChecked = 0
        val mergedRows = LinkedHashMap<String, DocSyncToolWindowFactory.ReportRowData>()
        val entries = groupedFiles.entries.toList()

        for ((idx, entry) in entries.withIndex()) {
            if (indicator.isCanceled) {
                return CommitCheckOutcome.Canceled
            }
            val (target, files) = entry
            val label = target.matchedRule ?: "默认模块"
            indicator.text = "DocSync: 正在检测 [$label] (${files.size} 个文件)..."
            if (entries.size > 1) {
                indicator.fraction = idx.toDouble() / entries.size.toDouble()
            }

            val res = DocSyncCliRunner.runCheckJsonForFiles(
                project = project,
                files = files.map { it.absolutePath },
                target = target,
                indicator = indicator,
                stateOverride = configSnapshot.stateSnapshot
            )
            if (res.exitCode == DocSyncCliRunner.EXIT_CODE_CANCELED || indicator.isCanceled) {
                return CommitCheckOutcome.Canceled
            }
            if (DocSyncCliRunner.isNotFoundError(res)) {
                return CommitCheckOutcome.CliNotInstalled(res)
            }
            if (DocSyncCliRunner.isOutdatedCliFlagError(res)) {
                return CommitCheckOutcome.CliError(res)
            }

            val parsed = DriftReportParser.parse(res.stdout)
            if (parsed == null) {
                if (res.exitCode == 0) continue
                return CommitCheckOutcome.CliError(res)
            }

            totalChecked += parsed.checkedEndpoints
            for (ep in parsed.endpoints) {
                val dedupeKey = "${target.matchedRule.orEmpty()}|${ep.key}"
                mergedRows.putIfAbsent(
                    dedupeKey,
                    DocSyncToolWindowFactory.ReportRowData(
                        drift = ep,
                        moduleName = target.matchedRule.orEmpty(),
                        target = target
                    )
                )
            }
        }

        if (entries.size > 1) {
            indicator.fraction = 1.0
        }

        val rows = mergedRows.values.toList()
        val endpoints = rows.map { it.drift }
        var breaking = 0
        var warning = 0
        var zombie = 0
        for (ep in endpoints) {
            when (ep.severity.uppercase()) {
                "BREAKING" -> breaking++
                "WARNING" -> warning++
                "ZOMBIE" -> zombie++
            }
        }
        val mergedReport = DriftReport(
            checkedEndpoints = totalChecked,
            driftedEndpoints = endpoints.size,
            breakingCount = breaking,
            warningCount = warning,
            zombieCount = zombie,
            endpoints = endpoints
        )
        return CommitCheckOutcome.Success(
            report = mergedReport,
            rows = rows,
            configSnapshot = configSnapshot,
            syncTargetConfigured = syncTargetConfigured,
            syncDisabledReason = syncDisabledReason,
            platformName = platformName
        )
    }

    private fun resolveTargetGroups(
        files: List<File>,
        stateSnapshot: DocSyncSettings.State
    ): Map<ResolvedTarget, List<File>> {
        val basePath = project.basePath?.replace('\\', '/')?.trimEnd('/')
        val lfs = LocalFileSystem.getInstance()
        val grouped = LinkedHashMap<ResolvedTarget, MutableList<File>>()

        for (file in files) {
            val vf = lfs.findFileByIoFile(file)
            val moduleName = if (vf != null) ModuleUtilCore.findModuleForFile(vf, project)?.name else null
            val normPath = file.normalize().path.replace('\\', '/')
            val relPath = if (!basePath.isNullOrBlank() && normPath.startsWith("$basePath/", ignoreCase = true)) {
                normPath.substring(basePath.length + 1)
            } else {
                normPath
            }
            val target = DocSyncSettings.resolveTarget(stateSnapshot, moduleName, relPath)
            grouped.computeIfAbsent(target) { mutableListOf() }.add(file)
        }
        return grouped
    }

    private fun isNonLocalPatchExecutor(executor: CommitExecutor?): Boolean {
        if (executor == null) return false
        val name = executor.javaClass.name
        return name.contains("Patch", ignoreCase = true) ||
            name.contains("Shelf", ignoreCase = true)
    }

    private fun useChineseUi(): Boolean {
        val lang = DocSyncSettings.getInstance(project).state.uiLang.trim().lowercase()
        return when (lang) {
            "zh" -> true
            "en" -> false
            else -> Locale.getDefault().language.equals("zh", ignoreCase = true)
        }
    }

    private sealed class CommitCheckOutcome {
        data object NotConfigured : CommitCheckOutcome()
        data object Canceled : CommitCheckOutcome()
        data class CliNotInstalled(val result: CliResult) : CommitCheckOutcome()
        data class CliError(val result: CliResult) : CommitCheckOutcome()
        data class Success(
            val report: DriftReport,
            val rows: List<DocSyncToolWindowFactory.ReportRowData>,
            val configSnapshot: DocSyncConfigSnapshot,
            val syncTargetConfigured: Boolean,
            val syncDisabledReason: String?,
            val platformName: String
        ) : CommitCheckOutcome()
    }

    private sealed class SyncOutcome {
        data class Succeeded(val count: Int, val detail: String) : SyncOutcome()
        data class AbortedByConfigChange(val reason: String, val syncedCount: Int) : SyncOutcome()
        data object Canceled : SyncOutcome()
        data class Failed(val moduleLabel: String, val result: CliResult) : SyncOutcome()
    }

    companion object {
        private val LOG = Logger.getInstance(DocSyncCheckinHandlerFactory::class.java)
        private val cliMissingNotifiedProjects = ConcurrentHashMap.newKeySet<String>()
    }
}
