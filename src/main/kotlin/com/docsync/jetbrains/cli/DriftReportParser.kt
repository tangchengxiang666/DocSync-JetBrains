package com.docsync.jetbrains.cli

import com.google.gson.JsonObject
import com.google.gson.JsonParser

data class DriftItem(
    val severity: String,
    val changeType: String,
    val path: String,
    val message: String,
    val oldType: String = "",
    val newType: String = ""
)

data class EndpointDrift(
    val method: String,
    val path: String,
    val severity: String,
    val items: List<DriftItem>,
    val sourceFile: String = "",
    val line: Int = 0
) {
    val key: String get() = "$method $path"
    val isZombie: Boolean get() = severity.equals("ZOMBIE", ignoreCase = true)
}

data class DriftReport(
    val checkedEndpoints: Int,
    val driftedEndpoints: Int,
    val breakingCount: Int,
    val warningCount: Int,
    val zombieCount: Int,
    val endpoints: List<EndpointDrift>
)

object DriftReportParser {

    fun parse(rawOutput: String): DriftReport? {
        val start = rawOutput.indexOf('{')
        val end = rawOutput.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val jsonSlice = rawOutput.substring(start, end + 1)

        return try {
            val root = JsonParser.parseString(jsonSlice).asJsonObject
            val endpoints = mutableListOf<EndpointDrift>()
            val epArr = root.getAsJsonArray("endpoints")
            if (epArr != null) {
                for (el in epArr) {
                    if (!el.isJsonObject) continue
                    val obj = el.asJsonObject
                    val items = mutableListOf<DriftItem>()
                    val itemArr = obj.getAsJsonArray("items")
                    if (itemArr != null) {
                        for (itEl in itemArr) {
                            if (!itEl.isJsonObject) continue
                            val itObj = itEl.asJsonObject
                            items.add(
                                DriftItem(
                                    severity = itObj.str("severity"),
                                    changeType = itObj.str("changeType"),
                                    path = itObj.str("path"),
                                    message = itObj.str("message"),
                                    oldType = itObj.str("oldType"),
                                    newType = itObj.str("newType")
                                )
                            )
                        }
                    }
                    endpoints.add(
                        EndpointDrift(
                            method = obj.str("method"),
                            path = obj.str("path"),
                            severity = obj.str("severity"),
                            items = items,
                            sourceFile = obj.str("sourceFile"),
                            line = obj.int("line")
                        )
                    )
                }
            }
            DriftReport(
                checkedEndpoints = root.int("checkedEndpoints"),
                driftedEndpoints = root.int("driftedEndpoints"),
                breakingCount = root.int("breakingCount"),
                warningCount = root.int("warningCount"),
                zombieCount = root.int("zombieCount"),
                endpoints = endpoints
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun JsonObject.str(key: String): String {
        val el = get(key) ?: return ""
        return if (el.isJsonNull) "" else el.asString
    }

    private fun JsonObject.int(key: String): Int {
        val el = get(key) ?: return 0
        return if (el.isJsonNull) 0 else el.asInt
    }
}
