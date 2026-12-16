package com.docsync.jetbrains.spring

import com.intellij.psi.PsiAnnotation
import com.intellij.psi.PsiAnnotationMemberValue
import com.intellij.psi.PsiArrayInitializerMemberValue
import com.intellij.psi.PsiClass
import com.intellij.psi.PsiLiteralExpression
import com.intellij.psi.PsiMethod
import com.intellij.psi.PsiReferenceExpression

data class SpringEndpoint(
    val httpMethod: String,
    val path: String
) {
    val key: String get() = "$httpMethod $path"
}

object SpringEndpointResolver {
    private val mappingAnnotations = mapOf(
        "GetMapping" to "GET",
        "org.springframework.web.bind.annotation.GetMapping" to "GET",
        "PostMapping" to "POST",
        "org.springframework.web.bind.annotation.PostMapping" to "POST",
        "PutMapping" to "PUT",
        "org.springframework.web.bind.annotation.PutMapping" to "PUT",
        "DeleteMapping" to "DELETE",
        "org.springframework.web.bind.annotation.DeleteMapping" to "DELETE",
        "PatchMapping" to "PATCH",
        "org.springframework.web.bind.annotation.PatchMapping" to "PATCH",
        "RequestMapping" to "",
        "org.springframework.web.bind.annotation.RequestMapping" to ""
    )

    private val controllerAnnotations = setOf(
        "RestController",
        "org.springframework.web.bind.annotation.RestController",
        "Controller",
        "org.springframework.stereotype.Controller"
    )

    fun resolve(method: PsiMethod): SpringEndpoint? {
        val containingClass = method.containingClass ?: return null
        if (!isController(containingClass)) return null

        var methodAnn: PsiAnnotation? = null
        var httpMethod = ""
        for (ann in method.annotations) {
            val qName = ann.qualifiedName ?: ann.nameReferenceElement?.referenceName ?: continue
            val matched = mappingAnnotations[qName]
            if (matched != null) {
                methodAnn = ann
                httpMethod = matched
                break
            }
        }
        if (methodAnn == null) return null

        if (httpMethod.isEmpty()) {
            httpMethod = extractRequestMethod(methodAnn) ?: "GET"
        }

        val classPrefix = extractClassPrefix(containingClass)
        val methodPath = extractFirstPath(methodAnn)
        val fullPath = joinPaths(classPrefix, methodPath)
        return SpringEndpoint(httpMethod, fullPath)
    }

    private fun isController(cls: PsiClass): Boolean {
        for (ann in cls.annotations) {
            val qName = ann.qualifiedName ?: ann.nameReferenceElement?.referenceName ?: continue
            if (qName in controllerAnnotations) return true
        }
        return false
    }

    private fun extractClassPrefix(cls: PsiClass): String {
        for (ann in cls.annotations) {
            val qName = ann.qualifiedName ?: ann.nameReferenceElement?.referenceName ?: continue
            if (qName == "RequestMapping" || qName == "org.springframework.web.bind.annotation.RequestMapping") {
                return extractFirstPath(ann)
            }
        }
        return ""
    }

    private fun extractFirstPath(ann: PsiAnnotation): String {
        val attr = ann.findDeclaredAttributeValue("value")
            ?: ann.findDeclaredAttributeValue("path")
            ?: return ""
        return extractStringValue(attr)
    }

    private fun extractStringValue(valExpr: PsiAnnotationMemberValue?): String {
        return when (valExpr) {
            is PsiLiteralExpression -> valExpr.value?.toString().orEmpty()
            is PsiArrayInitializerMemberValue -> valExpr.initializers.firstOrNull()?.let { extractStringValue(it) }.orEmpty()
            else -> valExpr?.text?.trim()?.removeSurrounding("\"")?.removeSurrounding("{", "}")?.trim()?.removeSurrounding("\"").orEmpty()
        }
    }

    private fun extractRequestMethod(ann: PsiAnnotation): String? {
        val attr = ann.findDeclaredAttributeValue("method") ?: return null
        val raw = when (attr) {
            is PsiArrayInitializerMemberValue -> attr.initializers.firstOrNull()?.text
            is PsiReferenceExpression -> attr.referenceName
            else -> attr.text
        } ?: return null
        val cleaned = raw.substringAfterLast('.').trim().uppercase()
        return if (cleaned in setOf("GET", "POST", "PUT", "DELETE", "PATCH")) cleaned else null
    }

    private fun joinPaths(base: String, sub: String): String {
        val raw = ("/" + base.trim('/') + "/" + sub.trim('/'))
            .replace(Regex("/+"), "/")
        return if (raw.length > 1) raw.trimEnd('/') else "/"
    }
}
