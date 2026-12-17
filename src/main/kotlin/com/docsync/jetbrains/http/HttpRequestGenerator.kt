package com.docsync.jetbrains.http

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlin.math.ceil
import kotlin.math.max

/**
 * Pure, UI-independent generator that converts an OpenAPI 3.0.3 JSON document
 * (from `docsync export --format json`) into a ready-to-run JetBrains HTTP Client (`.http`) request.
 */
object HttpRequestGenerator {

    const val DEFAULT_BASE_URL = "http://localhost:8080"
    const val MAX_DEPTH = 6

    private val PATH_PARAM_REGEX = Regex("""\{([^}/]+)\}""")
    private val SANITIZE_FILE_REGEX = Regex("""[^a-z0-9]+""")
    private val prettyGson = GsonBuilder()
        .setPrettyPrinting()
        .disableHtmlEscaping()
        .create()

    fun inferBaseUrl(specUrl: String?): String {
        val raw = specUrl?.trim().orEmpty()
        if (raw.isEmpty()) return DEFAULT_BASE_URL
        return try {
            val uri = URI(raw)
            val scheme = uri.scheme?.lowercase()
            val host = uri.host
            if ((scheme == "http" || scheme == "https") && !host.isNullOrBlank()) {
                val portPart = if (uri.port > 0) ":${uri.port}" else ""
                "$scheme://$host$portPart"
            } else {
                DEFAULT_BASE_URL
            }
        } catch (_: Exception) {
            DEFAULT_BASE_URL
        }
    }

    fun buildScratchFileName(method: String, path: String): String {
        val m = method.trim().lowercase().ifEmpty { "get" }
        val sanitized = path.trim()
            .lowercase()
            .replace("{", "")
            .replace("}", "")
            .replace(SANITIZE_FILE_REGEX, "-")
            .trim('-')
            .take(64)
            .ifEmpty { "root" }
        return "docsync-$m-$sanitized.http"
    }

    fun generateFromOpenApiJson(
        openApiJson: String,
        preferredMethod: String? = null,
        preferredPath: String? = null,
        defaultBaseUrl: String = DEFAULT_BASE_URL
    ): String? {
        val start = openApiJson.indexOf('{')
        val end = openApiJson.lastIndexOf('}')
        if (start < 0 || end <= start) return null

        val root = try {
            JsonParser.parseString(openApiJson.substring(start, end + 1)).asJsonObject
        } catch (_: Exception) {
            return null
        }

        val pathsObj = root.getAsJsonObject("paths") ?: return null
        val components = extractComponentSchemas(root)
        val matched = selectOperation(pathsObj, preferredMethod, preferredPath) ?: return null

        return renderOperation(
            method = matched.method,
            path = matched.path,
            pathItem = matched.pathItem,
            operation = matched.operation,
            components = components,
            baseUrl = defaultBaseUrl.ifBlank { DEFAULT_BASE_URL }
        )
    }

    fun generateFallbackTemplate(
        method: String,
        path: String,
        defaultBaseUrl: String = DEFAULT_BASE_URL,
        note: String? = null
    ): String {
        val upperMethod = method.trim().uppercase().ifEmpty { "GET" }
        val normPath = normalizePath(path)
        val baseUrl = defaultBaseUrl.ifBlank { DEFAULT_BASE_URL }

        val pathParams = LinkedHashMap<String, String>()
        for (match in PATH_PARAM_REGEX.findAll(normPath)) {
            val name = extractPathParamName(match.groupValues[1])
            if (name.isNotEmpty() && !pathParams.containsKey(name)) {
                pathParams[name] = urlEncodeComponent(sampleScalarForParamName(name))
            }
        }

        val renderedPath = PATH_PARAM_REGEX.replace(normPath) { mr ->
            val name = extractPathParamName(mr.groupValues[1])
            if (name.isNotEmpty()) "{{$name}}" else mr.value
        }

        return buildString {
            appendLine("### $upperMethod $normPath")
            if (!note.isNullOrBlank()) {
                appendLine("# $note")
            }
            appendLine("@baseUrl = $baseUrl")
            for ((name, value) in pathParams) {
                appendLine("@$name = $value")
            }
            appendLine()
            appendLine("$upperMethod {{baseUrl}}$renderedPath")
            appendLine("Accept: application/json")
            if (upperMethod in setOf("POST", "PUT", "PATCH")) {
                appendLine("Content-Type: application/json")
                appendLine()
                appendLine("{}")
            }
        }.trimEnd() + "\n"
    }

    fun generateSampleJson(
        schema: JsonObject,
        components: Map<String, JsonObject>,
        fieldName: String = "",
        activeRefs: Set<String> = emptySet(),
        depth: Int = 0
    ): JsonElement {
        // 1. Handle $ref with immutable activeRefs cycle detection + MAX_DEPTH guard
        val refStr = schema.optString("\$ref")
        if (refStr.isNotEmpty()) {
            val refName = extractRefName(refStr)
            if (refName in activeRefs || depth >= MAX_DEPTH) {
                return JsonObject()
            }
            val target = components[refName] ?: return JsonObject()
            return generateSampleJson(
                schema = target,
                components = components,
                fieldName = fieldName,
                activeRefs = activeRefs + refName,
                depth = depth + 1
            )
        }

        // 2. Explicit example wins when present
        schema.get("example")?.let { exampleEl ->
            if (!exampleEl.isJsonNull) {
                return coerceExample(exampleEl, schema.optString("type"))
            }
        }

        // 3. Non-empty enum -> first element
        schema.getAsJsonArray("enum")?.let { enumArr ->
            if (enumArr.size() > 0 && !enumArr[0].isJsonNull) {
                return enumArr[0].deepCopy()
            }
        }

        // 4. Composite schemas: allOf / oneOf / anyOf (bounded by MAX_DEPTH)
        schema.getAsJsonArray("allOf")?.let { allOf ->
            if (allOf.size() > 0) {
                return generateAllOfObject(allOf, components, activeRefs, depth)
            }
        }
        schema.getAsJsonArray("oneOf")?.let { oneOf ->
            val first = oneOf.firstOrNull { it.isJsonObject }?.asJsonObject
            if (first != null) {
                if (depth >= MAX_DEPTH) return JsonObject()
                return generateSampleJson(first, components, fieldName, activeRefs, depth + 1)
            }
        }
        schema.getAsJsonArray("anyOf")?.let { anyOf ->
            val first = anyOf.firstOrNull { it.isJsonObject }?.asJsonObject
            if (first != null) {
                if (depth >= MAX_DEPTH) return JsonObject()
                return generateSampleJson(first, components, fieldName, activeRefs, depth + 1)
            }
        }

        val type = schema.optString("type").lowercase()
        val hasProps = schema.getAsJsonObject("properties")?.size()?.let { it > 0 } == true

        return when {
            type == "array" || (type.isEmpty() && schema.has("items")) -> {
                generateSampleArray(schema, components, fieldName, activeRefs, depth)
            }
            type == "object" || hasProps -> {
                generateSampleObject(schema, components, activeRefs, depth)
            }
            type == "integer" -> JsonPrimitive(generateSampleInteger(schema, fieldName))
            type == "number" -> JsonPrimitive(generateSampleNumber(schema, fieldName))
            type == "boolean" -> JsonPrimitive(generateSampleBoolean(fieldName))
            type == "string" -> JsonPrimitive(generateSampleString(schema, fieldName))
            else -> {
                schema.get("default")?.takeIf { !it.isJsonNull }?.deepCopy()
                    ?: JsonPrimitive(generateSampleString(schema, fieldName))
            }
        }
    }

    private fun generateSampleArray(
        schema: JsonObject,
        components: Map<String, JsonObject>,
        fieldName: String,
        activeRefs: Set<String>,
        depth: Int
    ): JsonArray {
        val arr = JsonArray()
        if (depth >= MAX_DEPTH) return arr
        val items = schema.getAsJsonObject("items") ?: return arr

        // If items directly references an already-active schema (e.g. CategoryVO.children -> CategoryVO),
        // terminate cleanly with an empty array [] rather than [{}].
        val itemRef = items.optString("\$ref")
        if (itemRef.isNotEmpty()) {
            val refName = extractRefName(itemRef)
            if (refName in activeRefs || depth + 1 >= MAX_DEPTH) {
                return arr
            }
        }

        arr.add(generateSampleJson(items, components, fieldName, activeRefs, depth + 1))
        return arr
    }

    private fun generateSampleObject(
        schema: JsonObject,
        components: Map<String, JsonObject>,
        activeRefs: Set<String>,
        depth: Int
    ): JsonObject {
        val obj = JsonObject()
        if (depth >= MAX_DEPTH) return obj
        val props = schema.getAsJsonObject("properties") ?: return obj

        val requiredSet = LinkedHashSet<String>()
        schema.getAsJsonArray("required")?.forEach { el ->
            if (el.isJsonPrimitive) requiredSet.add(el.asString)
        }

        val orderedKeys = LinkedHashSet<String>()
        for (req in requiredSet) {
            if (props.has(req)) orderedKeys.add(req)
        }
        for (key in props.keySet()) {
            orderedKeys.add(key)
        }

        for (key in orderedKeys) {
            val propSchema = props.getAsJsonObject(key) ?: continue
            obj.add(key, generateSampleJson(propSchema, components, key, activeRefs, depth + 1))
        }
        return obj
    }

    private fun generateAllOfObject(
        allOf: JsonArray,
        components: Map<String, JsonObject>,
        activeRefs: Set<String>,
        depth: Int
    ): JsonObject {
        val merged = JsonObject()
        if (depth >= MAX_DEPTH) return merged
        for (el in allOf) {
            if (!el.isJsonObject) continue
            val part = generateSampleJson(el.asJsonObject, components, "", activeRefs, depth + 1)
            if (part.isJsonObject) {
                for ((k, v) in part.asJsonObject.entrySet()) {
                    merged.add(k, v)
                }
            }
        }
        return merged
    }

    private fun generateSampleInteger(schema: JsonObject, fieldName: String): Long {
        val lower = fieldName.lowercase()
        val base = when {
            lower.contains("page") && !lower.contains("size") -> 1L
            lower == "current" -> 1L
            lower.contains("size") || lower.contains("limit") -> 10L
            else -> 1L
        }
        val minVal = schema.optDouble("minimum")
        return if (minVal != null) {
            max(base, ceil(minVal).toLong())
        } else {
            base
        }
    }

    private fun generateSampleNumber(schema: JsonObject, fieldName: String): Double {
        val lower = fieldName.lowercase()
        val base = when {
            lower.contains("price") || lower.contains("amount") || lower.contains("total") || lower.contains("fee") -> 99.95
            else -> 1.0
        }
        val minVal = schema.optDouble("minimum")
        return if (minVal != null && minVal > base) minVal else base
    }

    private fun generateSampleBoolean(fieldName: String): Boolean {
        val lower = fieldName.lowercase()
        return lower.contains("enable") || lower.contains("active")
    }

    private fun generateSampleString(schema: JsonObject, fieldName: String): String {
        val format = schema.optString("format").lowercase()
        val lower = fieldName.lowercase()

        var value = when {
            format == "date-time" || fieldName.endsWith("Time") || fieldName.endsWith("At") -> "2026-01-01T12:00:00Z"
            format == "date" || fieldName.endsWith("Date") -> "2026-01-01"
            format == "uuid" -> "550e8400-e29b-41d4-a716-446655440000"
            format == "email" || lower.contains("email") -> "demo@example.com"
            format == "uri" || format == "url" || fieldName.endsWith("Url") || lower.endsWith("url") -> "https://example.com"
            lower.contains("phone") || lower.contains("mobile") -> "13800138000"
            lower.contains("name") -> "demo"
            else -> "string"
        }

        val minLen = schema.optInt("minLength")
        if (minLen != null && minLen > value.length) {
            value = value + "a".repeat((minLen - value.length).coerceAtMost(64))
        }
        return value
    }

    private fun coerceExample(exampleEl: JsonElement, type: String): JsonElement {
        if (!exampleEl.isJsonPrimitive) return exampleEl.deepCopy()
        val prim = exampleEl.asJsonPrimitive
        if (!prim.isString) return prim.deepCopy()

        val raw = prim.asString
        return when (type.lowercase()) {
            "integer" -> raw.toLongOrNull()?.let { JsonPrimitive(it) } ?: prim.deepCopy()
            "number" -> raw.toDoubleOrNull()?.let { JsonPrimitive(it) } ?: prim.deepCopy()
            "boolean" -> when (raw.lowercase()) {
                "true" -> JsonPrimitive(true)
                "false" -> JsonPrimitive(false)
                else -> prim.deepCopy()
            }
            else -> prim.deepCopy()
        }
    }

    private fun renderOperation(
        method: String,
        path: String,
        pathItem: JsonObject,
        operation: JsonObject,
        components: Map<String, JsonObject>,
        baseUrl: String
    ): String {
        val upperMethod = method.uppercase()
        val normPath = normalizePath(path)
        val summary = operation.optString("summary").ifBlank { operation.optString("operationId") }

        val allParams = collectParameters(pathItem, operation, components)
        val pathParams = LinkedHashMap<String, String>()
        val queryParams = mutableListOf<Pair<String, String>>()
        val headerParams = LinkedHashMap<String, String>()

        for (param in allParams) {
            val rawName = param.optString("name")
            val location = param.optString("in").lowercase()
            if (rawName.isEmpty()) continue
            val sampleVal = sampleParameterValue(param, components)
            when (location) {
                "path" -> {
                    val name = extractPathParamName(rawName)
                    if (name.isNotEmpty()) {
                        pathParams[name] = urlEncodeComponent(sampleVal)
                    }
                }
                "query" -> queryParams.add(rawName to sampleVal)
                "header" -> headerParams[sanitizeHeaderValue(rawName)] = sanitizeHeaderValue(sampleVal)
            }
        }

        // Ensure every {placeholder} in the URL path has a corresponding @variable
        for (mr in PATH_PARAM_REGEX.findAll(normPath)) {
            val name = extractPathParamName(mr.groupValues[1])
            if (name.isNotEmpty() && !pathParams.containsKey(name)) {
                pathParams[name] = urlEncodeComponent(sampleScalarForParamName(name))
            }
        }

        val renderedPath = PATH_PARAM_REGEX.replace(normPath) { mr ->
            val name = extractPathParamName(mr.groupValues[1])
            if (name.isNotEmpty()) "{{$name}}" else mr.value
        }
        val querySuffix = if (queryParams.isEmpty()) {
            ""
        } else {
            "?" + queryParams.joinToString("&") { (k, v) ->
                "${urlEncodeComponent(k)}=${urlEncodeComponent(v)}"
            }
        }

        val bodyPair = if (upperMethod in setOf("GET", "HEAD")) {
            null
        } else {
            extractRequestBody(operation, components)
        }

        return buildString {
            if (summary.isNotBlank()) {
                appendLine("### $summary - $upperMethod $normPath")
            } else {
                appendLine("### $upperMethod $normPath")
            }
            appendLine("@baseUrl = $baseUrl")
            for ((name, value) in pathParams) {
                appendLine("@$name = $value")
            }
            appendLine()
            appendLine("$upperMethod {{baseUrl}}$renderedPath$querySuffix")

            val hasAcceptHeader = headerParams.keys.any { it.equals("Accept", ignoreCase = true) }
            if (!hasAcceptHeader) {
                appendLine("Accept: application/json")
            }
            for ((k, v) in headerParams) {
                if (bodyPair != null && k.equals("Content-Type", ignoreCase = true)) continue
                appendLine("$k: $v")
            }
            if (bodyPair != null) {
                val (mediaType, bodyText) = bodyPair
                appendLine("Content-Type: $mediaType")
                appendLine()
                appendLine(bodyText)
            }
        }.trimEnd() + "\n"
    }

    private fun extractRequestBody(
        operation: JsonObject,
        components: Map<String, JsonObject>
    ): Pair<String, String>? {
        val reqBody = operation.getAsJsonObject("requestBody") ?: return null
        val content = reqBody.getAsJsonObject("content") ?: return null
        if (content.size() == 0) return null

        val preferredTypes = listOf("application/json", "application/merge-patch+json", "text/json")
        val mediaType = preferredTypes.firstOrNull { content.has(it) } ?: content.keySet().first()
        val mediaObj = content.getAsJsonObject(mediaType) ?: return null

        mediaObj.get("example")?.takeIf { !it.isJsonNull }?.let { ex ->
            return mediaType to prettyGson.toJson(ex)
        }

        val schema = mediaObj.getAsJsonObject("schema") ?: return null
        val sample = generateSampleJson(schema, components)
        return mediaType to prettyGson.toJson(sample)
    }

    private fun collectParameters(
        pathItem: JsonObject,
        operation: JsonObject,
        components: Map<String, JsonObject>
    ): List<JsonObject> {
        val merged = LinkedHashMap<String, JsonObject>()
        fun addFrom(arr: JsonArray?) {
            if (arr == null) return
            for (el in arr) {
                if (!el.isJsonObject) continue
                val obj = resolveParameterRef(el.asJsonObject, components)
                val key = "${obj.optString("in").lowercase()}:${obj.optString("name")}"
                merged[key] = obj
            }
        }
        addFrom(pathItem.getAsJsonArray("parameters"))
        addFrom(operation.getAsJsonArray("parameters"))
        return merged.values.toList()
    }

    private fun resolveParameterRef(param: JsonObject, components: Map<String, JsonObject>): JsonObject {
        val ref = param.optString("\$ref")
        if (ref.isEmpty()) return param
        val name = extractRefName(ref)
        return components[name] ?: param
    }

    private fun sampleParameterValue(param: JsonObject, components: Map<String, JsonObject>): String {
        val name = param.optString("name")
        param.get("example")?.takeIf { !it.isJsonNull }?.let { return elementToScalarString(it) }
        val schema = param.getAsJsonObject("schema")
        if (schema != null) {
            val sampleEl = generateSampleJson(schema, components, fieldName = name)
            return elementToScalarString(sampleEl)
        }
        return sampleScalarForParamName(name)
    }

    private fun elementToScalarString(el: JsonElement): String {
        return when {
            el.isJsonPrimitive -> el.asJsonPrimitive.asString
            el.isJsonArray && el.asJsonArray.size() > 0 -> elementToScalarString(el.asJsonArray[0])
            else -> "string"
        }
    }

    private fun sampleScalarForParamName(name: String): String {
        val lower = name.lowercase()
        return when {
            lower == "id" || lower.endsWith("id") -> "1"
            lower.contains("page") && !lower.contains("size") -> "1"
            lower.contains("size") || lower.contains("limit") -> "10"
            else -> "1"
        }
    }

    private data class MatchedOperation(
        val method: String,
        val path: String,
        val pathItem: JsonObject,
        val operation: JsonObject
    )

    private fun selectOperation(
        pathsObj: JsonObject,
        preferredMethod: String?,
        preferredPath: String?
    ): MatchedOperation? {
        val httpMethods = setOf("get", "post", "put", "delete", "patch", "head", "options")
        val allOps = mutableListOf<MatchedOperation>()
        for (pathKey in pathsObj.keySet()) {
            val pathItem = pathsObj.getAsJsonObject(pathKey) ?: continue
            for (m in pathItem.keySet()) {
                if (m.lowercase() !in httpMethods) continue
                val op = pathItem.getAsJsonObject(m) ?: continue
                allOps.add(MatchedOperation(m.uppercase(), pathKey, pathItem, op))
            }
        }
        if (allOps.isEmpty()) return null

        val normMethod = preferredMethod?.trim()?.uppercase().orEmpty()
        val normPath = preferredPath?.trim()?.takeIf { it.isNotEmpty() }?.let { normalizePath(it) }.orEmpty()

        if (normMethod.isNotEmpty() && normPath.isNotEmpty()) {
            allOps.firstOrNull {
                it.method.equals(normMethod, ignoreCase = true) &&
                    normalizePath(it.path).equals(normPath, ignoreCase = true)
            }?.let { return it }

            val targetTemplate = templatePath(normPath)
            allOps.firstOrNull {
                it.method.equals(normMethod, ignoreCase = true) &&
                    templatePath(normalizePath(it.path)).equals(targetTemplate, ignoreCase = true)
            }?.let { return it }

            allOps.firstOrNull {
                it.method.equals(normMethod, ignoreCase = true) &&
                    templatePath(normalizePath(it.path)).endsWith(targetTemplate, ignoreCase = true)
            }?.let { return it }
        }

        if (normMethod.isNotEmpty()) {
            allOps.firstOrNull { it.method.equals(normMethod, ignoreCase = true) }?.let { return it }
        }
        return allOps.first()
    }

    private fun extractComponentSchemas(root: JsonObject): Map<String, JsonObject> {
        val map = LinkedHashMap<String, JsonObject>()
        val components = root.getAsJsonObject("components") ?: return map
        val schemas = components.getAsJsonObject("schemas") ?: return map
        for (key in schemas.keySet()) {
            schemas.getAsJsonObject(key)?.let { map[key] = it }
        }
        return map
    }

    private fun extractRefName(ref: String): String = ref.substringAfterLast('/').trim()

    private fun extractPathParamName(rawPlaceholder: String): String =
        rawPlaceholder.substringBefore(':').trim()

    private fun urlEncodeComponent(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20")

    private fun sanitizeHeaderValue(raw: String): String =
        raw.replace('\r', ' ').replace('\n', ' ').trim()

    private fun normalizePath(path: String): String {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) return "/"
        return if (trimmed.startsWith("/")) trimmed else "/$trimmed"
    }

    private fun templatePath(path: String): String =
        PATH_PARAM_REGEX.replace(path, "{}").trimEnd('/').ifEmpty { "/" }

    private fun JsonObject.optString(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonPrimitive) el.asString else ""
    }

    private fun JsonObject.optDouble(key: String): Double? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asDouble else null
    }

    private fun JsonObject.optInt(key: String): Int? {
        val el = get(key) ?: return null
        return if (el.isJsonPrimitive && el.asJsonPrimitive.isNumber) el.asInt else null
    }
}
