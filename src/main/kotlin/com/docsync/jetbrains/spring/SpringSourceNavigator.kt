package com.docsync.jetbrains.spring

import com.docsync.jetbrains.cli.EndpointDrift
import com.docsync.jetbrains.ui.DocSyncLanguageNavigator
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiArrayType
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiClassType
import com.intellij.psi.PsiElement
import com.intellij.psi.PsiJavaFile
import com.intellij.psi.PsiManager
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiParameter
import com.intellij.psi.PsiType
import com.intellij.psi.impl.java.stubs.index.JavaAnnotationIndex
import com.intellij.psi.search.GlobalSearchScope
import java.io.File

class SpringJavaLanguageNavigator : DocSyncLanguageNavigator {
    override fun navigateToEndpoint(project: Project, drift: EndpointDrift): Boolean {
        if (drift.sourceFile.isNotBlank() && !drift.sourceFile.endsWith(".java", ignoreCase = true)) {
            return false
        }
        SpringSourceNavigator.navigateToEndpoint(project, drift)
        return true
    }

    override fun navigateToField(project: Project, drift: EndpointDrift, fieldPath: String): Boolean {
        if (drift.sourceFile.isNotBlank() && !drift.sourceFile.endsWith(".java", ignoreCase = true)) {
            return false
        }
        SpringSourceNavigator.navigateToField(project, drift, fieldPath)
        return true
    }
}

object SpringSourceNavigator {

    private val PATH_VAR_REGEX = Regex("\\{[^/]+}")
    private val UNWRAP_COLLECTION_TYPES = setOf(
        "java.util.List",
        "java.util.ArrayList",
        "java.util.LinkedList",
        "java.util.Set",
        "java.util.HashSet",
        "java.util.LinkedHashSet",
        "java.util.Collection",
        "java.lang.Iterable",
        "java.util.Optional",
        "org.springframework.http.ResponseEntity"
    )

    private data class NavTarget(
        val file: VirtualFile,
        val offset: Int = -1,
        val line: Int = 0
    )

    private data class FieldNavResult(
        val target: NavTarget?,
        val fallbackMethodName: String? = null
    )

    fun navigateToEndpoint(project: Project, drift: EndpointDrift) {
        if (DumbService.isDumb(project)) {
            notifyInfo(project, "IDE 正在建立索引", "请稍候索引完成后再跳转。")
            return
        }
        val navTarget = ApplicationManager.getApplication().runReadAction<NavTarget?> {
            val method = findEndpointMethod(project, drift)
            if (method != null) {
                psiElementToNavTarget(method)
            } else {
                val vf = resolveVirtualFile(project, drift.sourceFile)
                if (vf != null) {
                    NavTarget(vf, offset = -1, line = (drift.line - 1).coerceAtLeast(0))
                } else {
                    null
                }
            }
        }
        if (navTarget != null) {
            openNavTarget(project, navTarget)
            return
        }
        notifyInfo(project, "未找到接口声明", "代码中未定位到 ${drift.key}（可能是文档残留的僵尸接口）。")
    }

    fun navigateToField(project: Project, drift: EndpointDrift, fieldPath: String) {
        if (DumbService.isDumb(project)) {
            notifyInfo(project, "IDE 正在建立索引", "请稍候索引完成后再跳转。")
            return
        }
        val cleanPath = fieldPath.trim()
        val result = ApplicationManager.getApplication().runReadAction<FieldNavResult> {
            val method = findEndpointMethod(project, drift)
            if (method == null) {
                val vf = resolveVirtualFile(project, drift.sourceFile)
                val fallback = vf?.let { NavTarget(it, offset = -1, line = (drift.line - 1).coerceAtLeast(0)) }
                return@runReadAction FieldNavResult(fallback)
            }
            if (cleanPath.isEmpty() || cleanPath == "-" || cleanPath == "endpoint") {
                return@runReadAction FieldNavResult(psiElementToNavTarget(method))
            }
            val target = resolveFieldTarget(method, cleanPath)
            if (target != null) {
                FieldNavResult(psiElementToNavTarget(target))
            } else {
                FieldNavResult(psiElementToNavTarget(method), fallbackMethodName = method.name)
            }
        }

        if (result.target != null) {
            openNavTarget(project, result.target)
            if (result.fallbackMethodName != null) {
                notifyInfo(
                    project,
                    "已跳转到接口方法",
                    "未在代码中找到字段 $cleanPath（可能已删除或为动态结构），已定位到接口方法 ${result.fallbackMethodName}。"
                )
            }
        } else {
            notifyInfo(project, "未找到接口声明", "代码中未定位到 ${drift.key}（可能是文档残留的僵尸接口）。")
        }
    }

    private fun psiElementToNavTarget(element: PsiElement): NavTarget? {
        val navEl = element.navigationElement ?: element
        val vf = navEl.containingFile?.virtualFile ?: return null
        return NavTarget(vf, offset = navEl.textOffset.coerceAtLeast(0))
    }

    private fun openNavTarget(project: Project, target: NavTarget) {
        val desc = if (target.offset >= 0) {
            OpenFileDescriptor(project, target.file, target.offset)
        } else {
            OpenFileDescriptor(project, target.file, target.line, 0)
        }
        desc.navigate(true)
    }

    private fun findEndpointMethod(project: Project, drift: EndpointDrift): PsiMethod? {
        val targetMethod = drift.method.uppercase()
        val targetTmpl = normalizePathTemplate(drift.path)

        // Fast path: direct lookup in sourceFile reported by DocSync CLI
        val vf = resolveVirtualFile(project, drift.sourceFile)
        if (vf != null) {
            val psiFile = PsiManager.getInstance(project).findFile(vf) as? PsiJavaFile
            if (psiFile != null) {
                for (cls in psiFile.classes) {
                    val found = findMethodInClass(cls, targetMethod, targetTmpl)
                    if (found != null) return found
                }
            }
        }

        // Fallback: search Spring Controller classes via IntelliJ PSI index
        val scope = GlobalSearchScope.projectScope(project)
        val annotationNames = listOf("RestController", "Controller")
        val visited = HashSet<PsiClass>()
        for (annName in annotationNames) {
            val annotations = try {
                JavaAnnotationIndex.getInstance().getAnnotations(annName, project, scope)
            } catch (_: Throwable) {
                emptyList()
            }
            for (ann in annotations) {
                val cls = ann.parent?.parent as? PsiClass ?: continue
                if (!visited.add(cls)) continue
                val found = findMethodInClass(cls, targetMethod, targetTmpl)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findMethodInClass(cls: PsiClass, targetMethod: String, targetTmpl: String): PsiMethod? {
        for (m in cls.methods) {
            val ep = SpringEndpointResolver.resolve(m) ?: continue
            if (ep.httpMethod.equals(targetMethod, ignoreCase = true) &&
                normalizePathTemplate(ep.path) == targetTmpl
            ) {
                return m
            }
        }
        return null
    }

    private fun resolveVirtualFile(project: Project, sourceFile: String): com.intellij.openapi.vfs.VirtualFile? {
        if (sourceFile.isBlank()) return null
        val direct = File(sourceFile)
        val file = if (direct.isAbsolute) {
            direct
        } else {
            val base = project.basePath ?: return null
            File(base, sourceFile)
        }
        val normPath = file.absolutePath.replace('\\', '/')
        return LocalFileSystem.getInstance().findFileByPath(normPath)
    }

    private fun resolveFieldTarget(method: PsiMethod, fieldPath: String): PsiElement? {
        val rawSegments = fieldPath.split('.')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (rawSegments.isEmpty()) return method

        val first = rawSegments[0].lowercase()
        return when {
            first == "query" || first == "path" || first == "header" -> {
                val paramName = rawSegments.getOrNull(1)?.removeSuffix("[]") ?: return method
                resolveParameterTarget(method, first, paramName, rawSegments.drop(2))
            }
            first == "requestbody" -> {
                val bodyParam = findRequestBodyParam(method) ?: return method
                val sub = rawSegments.drop(1)
                if (sub.isEmpty()) bodyParam else resolveTypeChain(bodyParam.type, sub, bodyParam)
            }
            first == "response" -> {
                val retType = method.returnType ?: return method
                // Skip HTTP status code segment like "200"
                val sub = if (rawSegments.size >= 2 && rawSegments[1].all { it.isDigit() }) {
                    rawSegments.drop(2)
                } else {
                    rawSegments.drop(1)
                }
                if (sub.isEmpty()) method else resolveTypeChain(retType, sub, method)
            }
            else -> resolveTypeChain(method.returnType, rawSegments, method)
        }
    }

    private fun resolveParameterTarget(
        method: PsiMethod,
        location: String,
        paramName: String,
        remaining: List<String>
    ): PsiElement? {
        val params = method.parameterList.parameters
        val annSimple = when (location) {
            "query" -> "RequestParam"
            "path" -> "PathVariable"
            "header" -> "RequestHeader"
            else -> ""
        }
        // 1. Direct parameter match by annotation name or Java parameter name
        for (p in params) {
            if (p.name == paramName) {
                return if (remaining.isEmpty()) p else resolveTypeChain(p.type, remaining, p)
            }
            if (annSimple.isNotEmpty()) {
                val ann = p.annotations.firstOrNull {
                    val qn = it.qualifiedName.orEmpty()
                    qn.endsWith(".$annSimple") || qn == annSimple
                }
                val declared = ann?.findAttributeValue("value")?.text?.trim('"')
                    ?.ifBlank { ann.findAttributeValue("name")?.text?.trim('"') }
                if (declared == paramName) {
                    return if (remaining.isEmpty()) p else resolveTypeChain(p.type, remaining, p)
                }
            }
        }
        // 2. Query object (POJO without @RequestBody)
        if (location == "query") {
            for (p in params) {
                if (hasAnnotation(p, "RequestBody")) continue
                val found = resolveTypeChain(p.type, listOf(paramName) + remaining, null)
                if (found != null) return found
            }
        }
        return null
    }

    private fun findRequestBodyParam(method: PsiMethod): PsiParameter? {
        val params = method.parameterList.parameters
        params.firstOrNull { hasAnnotation(it, "RequestBody") }?.let { return it }
        return params.firstOrNull { it.type is PsiClassType }
    }

    private fun hasAnnotation(param: PsiParameter, simpleName: String): Boolean {
        return param.annotations.any {
            val qn = it.qualifiedName.orEmpty()
            qn.endsWith(".$simpleName") || qn == simpleName
        }
    }

    private fun resolveTypeChain(
        startType: PsiType?,
        segments: List<String>,
        fallback: PsiElement?
    ): PsiElement? {
        var currentType: PsiType? = unwrapContainerType(startType)
        var lastResolved: PsiElement? = fallback

        for (rawSeg in segments) {
            val seg = rawSeg.removeSuffix("[]").trim()
            if (seg.isEmpty()) continue

            currentType = unwrapContainerType(currentType)
            val classType = currentType as? PsiClassType ?: break
            val resolveResult = classType.resolveGenerics()
            val psiClass = resolveResult.element ?: break
            val substitutor = resolveResult.substitutor

            lastResolved = psiClass
            val field = psiClass.findFieldByName(seg, true)
            if (field != null) {
                lastResolved = field
                currentType = substitutor.substitute(field.type)
            } else {
                // Also support Java record components / getter methods if field name differs
                val getterName = "get" + seg.replaceFirstChar { it.uppercaseChar() }
                val getter = psiClass.findMethodsByName(getterName, true).firstOrNull { it.parameterList.isEmpty }
                if (getter != null) {
                    lastResolved = getter
                    currentType = substitutor.substitute(getter.returnType)
                } else {
                    // Stop descending; return nearest owning class/field so user still lands in the right DTO
                    break
                }
            }
        }
        return lastResolved
    }

    private fun unwrapContainerType(type: PsiType?): PsiType? {
        var cur = type ?: return null
        var guard = 0
        while (guard++ < 6) {
            if (cur is PsiArrayType) {
                cur = cur.componentType
                continue
            }
            if (cur is PsiClassType) {
                val res = cur.resolveGenerics()
                val cls = res.element ?: break
                val qn = cls.qualifiedName.orEmpty()
                if (qn in UNWRAP_COLLECTION_TYPES) {
                    val params = cur.parameters
                    if (params.isNotEmpty()) {
                        cur = params[0]
                        continue
                    }
                }
            }
            break
        }
        return cur
    }

    private fun normalizePathTemplate(path: String): String {
        val norm = "/" + path.trim().trim('/')
        return PATH_VAR_REGEX.replace(norm, "{}")
    }

    private fun notifyInfo(project: Project, title: String, content: String) {
        NotificationGroupManager.getInstance()
            .getNotificationGroup("DocSync Notifications")
            .createNotification(title, content, NotificationType.INFORMATION)
            .notify(project)
    }
}
