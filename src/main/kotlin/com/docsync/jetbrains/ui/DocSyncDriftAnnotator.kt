package com.docsync.jetbrains.ui

import com.docsync.jetbrains.cli.DocSyncCliRunner
import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.settings.DocSyncSettings
import com.docsync.jetbrains.settings.ResolvedTarget
import com.docsync.jetbrains.spring.DocSyncFileDriftState
import com.docsync.jetbrains.spring.SpringEndpointLineMarkerProvider
import com.intellij.codeInspection.LocalQuickFixAndIntentionActionOnPsiElement
import com.intellij.lang.annotation.AnnotationHolder
import com.intellij.lang.annotation.Annotator
import com.intellij.lang.annotation.HighlightSeverity
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.module.ModuleUtilCore
import com.intellij.openapi.progress.ProgressIndicator
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.progress.Task
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.psi.PsiDocumentManager
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiFile

class DocSyncDriftAnnotator : Annotator {

    override fun annotate(element: PsiElement, holder: AnnotationHolder) {
        if (element !is PsiFile) return
        val psiFile = element
        val vf = psiFile.virtualFile ?: return
        val project = psiFile.project
        val report = DocSyncFileDriftState.getInstance(project).getReport(vf) ?: return

        val document = PsiDocumentManager.getInstance(project).getDocument(psiFile) ?: return
        val settings = DocSyncSettings.getInstance(project)
        val platformName = settings.activePlatformDisplayName()
        val canSync = settings.isSyncTargetConfigured()
        val target = resolveTarget(project, vf.path)

        for (ep in report.endpoints) {
            val lineIdx = ep.line - 1
            if (lineIdx < 0 || lineIdx >= document.lineCount) continue
            val lineStart = document.getLineStartOffset(lineIdx)
            val lineEnd = document.getLineEndOffset(lineIdx)
            val endOffset = lineEnd.coerceAtMost(document.textLength)
            if (lineStart >= endOffset) continue

            var start = lineStart
            while (start < endOffset && document.charsSequence[start].isWhitespace()) {
                start++
            }
            if (start >= endOffset) continue

            val range = TextRange(start, endOffset)
            val anchor = psiFile.findElementAt(start) ?: psiFile

            val severity = when (ep.severity.uppercase()) {
                "BREAKING" -> HighlightSeverity.ERROR
                "WARNING", "ZOMBIE" -> HighlightSeverity.WARNING
                else -> HighlightSeverity.WEAK_WARNING
            }
            val summary = buildDriftSummary(ep)
            val builder = holder.newAnnotation(severity, summary).range(range)
            if (!ep.isZombie && target != null) {
                if (canSync) {
                    builder.withFix(DocSyncSyncEndpointQuickFix(anchor, ep, target, vf.path, platformName))
                }
                builder.withFix(DocSyncPreviewPatchQuickFix(anchor, ep, target, vf.path))
            }
            builder.create()
        }
    }

    private fun buildDriftSummary(ep: EndpointDrift): String {
        val head = "DocSync: ${ep.method} ${ep.path} (${ep.severity})"
        if (ep.items.isEmpty()) return head
        val detail = ep.items.take(3).joinToString("; ") { it.message.ifBlank { it.changeType } }
        val more = if (ep.items.size > 3) " …" else ""
        return "$head — $detail$more"
    }

    private fun resolveTarget(project: Project, filePath: String): ResolvedTarget? {
        val settings = DocSyncSettings.getInstance(project)
        val modName = ApplicationManager.getApplication().runReadAction<String?> {
            val file = LocalFileSystem.getInstance().findFileByPath(filePath)
            file?.let { ModuleUtilCore.findModuleForFile(it, project)?.name }
        }
        val base = project.basePath?.replace('\\', '/')?.trimEnd('/')
        val rel = filePath.replace('\\', '/').let { p ->
            if (!base.isNullOrBlank() && p.startsWith("$base/", ignoreCase = true)) p.substring(base.length + 1) else p
        }
        return settings.resolveTarget(modName, rel)
    }
}

private class DocSyncSyncEndpointQuickFix(
    element: PsiElement,
    private val drift: EndpointDrift,
    private val target: ResolvedTarget,
    private val filePath: String,
    private val platformName: String
) : LocalQuickFixAndIntentionActionOnPsiElement(element) {

    override fun getText(): String = "DocSync: 同步此接口到 $platformName"

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    override fun invoke(project: Project, file: PsiFile, editor: Editor?, startElement: PsiElement, endElement: PsiElement) {
        SpringEndpointLineMarkerProvider.syncSingleEndpoint(
            project = project,
            endpointKey = drift.key,
            target = target,
            sourceFile = filePath
        )
    }
}

private class DocSyncPreviewPatchQuickFix(
    element: PsiElement,
    private val drift: EndpointDrift,
    private val target: ResolvedTarget,
    private val filePath: String
) : LocalQuickFixAndIntentionActionOnPsiElement(element) {

    override fun getText(): String = "DocSync: 预览此接口增量补丁"

    override fun getFamilyName(): String = text

    override fun startInWriteAction(): Boolean = false

    override fun invoke(project: Project, file: PsiFile, editor: Editor?, startElement: PsiElement, endElement: PsiElement) {
        DocSyncPlatformSupport.saveAllDocumentsNow()
        val canSync = DocSyncSettings.getInstance(project).isSyncTargetConfigured()
        ProgressManager.getInstance().run(object : Task.Backgroundable(
            project,
            "DocSync: 生成 ${drift.key} 补丁",
            true
        ) {
            override fun run(indicator: ProgressIndicator) {
                indicator.isIndeterminate = true
                val res = DocSyncCliRunner.runPatch(
                    project = project,
                    endpointFilter = drift.key,
                    syncTarget = false,
                    target = target,
                    fileFilter = filePath
                )
                ApplicationManager.getApplication().invokeLater {
                    if (project.isDisposed) return@invokeLater
                    if (res.exitCode == 0) {
                        PatchPreviewDialog(
                            project = project,
                            titleLabel = drift.key,
                            patchJson = res.stdout,
                            onConfirmSync = if (canSync) {
                                {
                                    SpringEndpointLineMarkerProvider.syncSingleEndpoint(
                                        project = project,
                                        endpointKey = drift.key,
                                        target = target,
                                        sourceFile = filePath
                                    )
                                }
                            } else {
                                null
                            }
                        ).show()
                    } else {
                        DocSyncPlatformSupport.notifyCliError(project, "DocSync 生成补丁失败", res)
                    }
                }
            }
        })
    }
}
