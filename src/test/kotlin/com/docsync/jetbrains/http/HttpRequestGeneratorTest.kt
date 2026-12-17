package com.docsync.jetbrains.http

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpRequestGeneratorTest {

    @Test
    fun generatesFullHttpRequestWithPathQueryHeaderAndBody() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/orders/{orderId}": {
                  "post": {
                    "summary": "创建订单",
                    "parameters": [
                      {
                        "name": "orderId",
                        "in": "path",
                        "required": true,
                        "schema": { "type": "integer" }
                      },
                      {
                        "name": "dryRun",
                        "in": "query",
                        "required": false,
                        "schema": { "type": "boolean" }
                      },
                      {
                        "name": "X-Tenant-Id",
                        "in": "header",
                        "required": true,
                        "schema": { "type": "string", "example": "tenant-001" }
                      }
                    ],
                    "requestBody": {
                      "required": true,
                      "content": {
                        "application/json": {
                          "schema": { "${'$'}ref": "#/components/schemas/CreateOrderReq" }
                        }
                      }
                    }
                  }
                }
              },
              "components": {
                "schemas": {
                  "CreateOrderReq": {
                    "type": "object",
                    "required": ["productId", "status"],
                    "properties": {
                      "remark": { "type": "string" },
                      "productId": { "type": "integer", "minimum": 10 },
                      "quantity": { "type": "integer", "example": 3 },
                      "status": { "type": "string", "enum": ["CREATED", "PAID"] }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val http = HttpRequestGenerator.generateFromOpenApiJson(
            openApiJson = openApiJson,
            preferredMethod = "POST",
            preferredPath = "/api/orders/{id}",
            defaultBaseUrl = "http://localhost:9090"
        )

        assertNotNull(http)
        val text = http!!
        assertTrue(text.contains("### 创建订单 - POST /api/orders/{orderId}"))
        assertTrue(text.contains("@baseUrl = http://localhost:9090"))
        assertTrue(text.contains("@orderId = 1"))
        assertTrue(text.contains("POST {{baseUrl}}/api/orders/{{orderId}}?dryRun=false"))
        assertTrue(text.contains("Accept: application/json"))
        assertTrue(text.contains("X-Tenant-Id: tenant-001"))
        assertTrue(text.contains("Content-Type: application/json"))

        val bodyJson = text.substringAfter("\n\n").substringAfter("\n\n").trim()
        val parsedBody = JsonParser.parseString(bodyJson).asJsonObject
        // Required fields appear first
        val keys = parsedBody.keySet().toList()
        assertEquals(listOf("productId", "status", "remark", "quantity"), keys)
        assertEquals(10L, parsedBody.get("productId").asLong)
        assertEquals("CREATED", parsedBody.get("status").asString)
        assertEquals(3L, parsedBody.get("quantity").asLong)
    }

    @Test
    fun preventsStackOverflowOnSelfReferencingSchema() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/categories": {
                  "post": {
                    "summary": "保存分类树",
                    "requestBody": {
                      "content": {
                        "application/json": {
                          "schema": { "${'$'}ref": "#/components/schemas/CategoryVO" }
                        }
                      }
                    }
                  }
                }
              },
              "components": {
                "schemas": {
                  "CategoryVO": {
                    "type": "object",
                    "properties": {
                      "id": { "type": "integer" },
                      "name": { "type": "string" },
                      "parent": { "${'$'}ref": "#/components/schemas/CategoryVO" },
                      "children": {
                        "type": "array",
                        "items": { "${'$'}ref": "#/components/schemas/CategoryVO" }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val http = HttpRequestGenerator.generateFromOpenApiJson(openApiJson, "POST", "/api/categories")
        assertNotNull(http)
        val bodyJson = http!!.substringAfter("Content-Type: application/json").trim()
        val parsed = JsonParser.parseString(bodyJson).asJsonObject
        assertEquals(1L, parsed.get("id").asLong)
        assertEquals("demo", parsed.get("name").asString)
        assertTrue(parsed.get("parent").asJsonObject.size() == 0)
        assertTrue(parsed.get("children").asJsonArray.size() == 0)
    }

    @Test
    fun preventsStackOverflowOnMutuallyRecursiveSchemas() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/orders": {
                  "post": {
                    "requestBody": {
                      "content": {
                        "application/json": {
                          "schema": { "${'$'}ref": "#/components/schemas/OrderDTO" }
                        }
                      }
                    }
                  }
                }
              },
              "components": {
                "schemas": {
                  "OrderDTO": {
                    "type": "object",
                    "properties": {
                      "orderNo": { "type": "string" },
                      "owner": { "${'$'}ref": "#/components/schemas/UserDTO" }
                    }
                  },
                  "UserDTO": {
                    "type": "object",
                    "properties": {
                      "email": { "type": "string", "format": "email" },
                      "latestOrder": { "${'$'}ref": "#/components/schemas/OrderDTO" }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val http = HttpRequestGenerator.generateFromOpenApiJson(openApiJson, "POST", "/api/orders")
        assertNotNull(http)
        val bodyJson = http!!.substringAfter("Content-Type: application/json").trim()
        val parsed = JsonParser.parseString(bodyJson).asJsonObject
        val owner = parsed.getAsJsonObject("owner")
        assertEquals("demo@example.com", owner.get("email").asString)
        assertEquals(0, owner.getAsJsonObject("latestOrder").size())
    }

    @Test
    fun expandsSiblingFieldsSharingSameRefSchema() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/shipments": {
                  "post": {
                    "requestBody": {
                      "content": {
                        "application/json": {
                          "schema": { "${'$'}ref": "#/components/schemas/ShipmentReq" }
                        }
                      }
                    }
                  }
                }
              },
              "components": {
                "schemas": {
                  "ShipmentReq": {
                    "type": "object",
                    "properties": {
                      "billingAddress": { "${'$'}ref": "#/components/schemas/AddressDTO" },
                      "shippingAddress": { "${'$'}ref": "#/components/schemas/AddressDTO" }
                    }
                  },
                  "AddressDTO": {
                    "type": "object",
                    "properties": {
                      "city": { "type": "string" },
                      "phone": { "type": "string" }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val http = HttpRequestGenerator.generateFromOpenApiJson(openApiJson, "POST", "/api/shipments")
        assertNotNull(http)
        val bodyJson = http!!.substringAfter("Content-Type: application/json").trim()
        val parsed = JsonParser.parseString(bodyJson).asJsonObject
        val billing = parsed.getAsJsonObject("billingAddress")
        val shipping = parsed.getAsJsonObject("shippingAddress")
        assertEquals("string", billing.get("city").asString)
        assertEquals("13800138000", billing.get("phone").asString)
        assertEquals("string", shipping.get("city").asString)
        assertEquals("13800138000", shipping.get("phone").asString)
    }

    @Test
    fun generatesHeuristicValuesAndHelpersCorrectly() {
        val schemaJson = """
            {
              "type": "object",
              "properties": {
                "createdAt": { "type": "string", "format": "date-time" },
                "birthDate": { "type": "string", "format": "date" },
                "traceId": { "type": "string", "format": "uuid" },
                "avatarUrl": { "type": "string" },
                "price": { "type": "number" },
                "pageSize": { "type": "integer" },
                "enabled": { "type": "boolean" },
                "code": { "type": "string", "minLength": 10 }
              }
            }
        """.trimIndent()
        val sample = HttpRequestGenerator.generateSampleJson(
            JsonParser.parseString(schemaJson).asJsonObject,
            emptyMap()
        ).asJsonObject

        assertEquals("2026-01-01T12:00:00Z", sample.get("createdAt").asString)
        assertEquals("2026-01-01", sample.get("birthDate").asString)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", sample.get("traceId").asString)
        assertEquals("https://example.com", sample.get("avatarUrl").asString)
        assertEquals(99.95, sample.get("price").asDouble, 0.001)
        assertEquals(10L, sample.get("pageSize").asLong)
        assertEquals(true, sample.get("enabled").asBoolean)
        assertTrue(sample.get("code").asString.length >= 10)

        assertEquals("http://localhost:9090", HttpRequestGenerator.inferBaseUrl("http://localhost:9090/v3/api-docs"))
        assertEquals("https://api.example.com", HttpRequestGenerator.inferBaseUrl("https://api.example.com/swagger.json"))
        assertEquals(HttpRequestGenerator.DEFAULT_BASE_URL, HttpRequestGenerator.inferBaseUrl(""))
        assertEquals("docsync-post-api-orders-orderid.http", HttpRequestGenerator.buildScratchFileName("POST", "/api/orders/{orderId}"))

        val fallback = HttpRequestGenerator.generateFallbackTemplate("POST", "/api/items/{itemId}", note = "fallback")
        assertTrue(fallback.contains("@itemId = 1"))
        assertTrue(fallback.contains("POST {{baseUrl}}/api/items/{{itemId}}"))
        assertTrue(fallback.contains("Content-Type: application/json"))
    }

    @Test
    fun urlEncodesQueryAndPathParamsWithSpacesChineseAndSpecialChars() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/search/{tag}": {
                  "get": {
                    "parameters": [
                      {
                        "name": "tag",
                        "in": "path",
                        "schema": { "type": "string", "example": "热门 分类&1" }
                      },
                      {
                        "name": "q filter",
                        "in": "query",
                        "schema": { "type": "string", "example": "hello world&a=b#c 中文" }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val http = HttpRequestGenerator.generateFromOpenApiJson(openApiJson, "GET", "/api/search/{tag}")
        assertNotNull(http)
        val text = http!!
        assertTrue(text.contains("@tag = %E7%83%AD%E9%97%A8%20%E5%88%86%E7%B1%BB%261"))
        assertTrue(
            text.contains(
                "GET {{baseUrl}}/api/search/{{tag}}?q%20filter=hello%20world%26a%3Db%23c%20%E4%B8%AD%E6%96%87"
            )
        )
    }

    @Test
    fun stripsRouteConstraintsFromPathPlaceholders() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/orders/{id:\\d+}/items/{itemId:int}": {
                  "get": {
                    "parameters": [
                      {
                        "name": "id:\\d+",
                        "in": "path",
                        "schema": { "type": "integer", "example": 42 }
                      }
                    ]
                  }
                }
              }
            }
        """.trimIndent()

        val http = HttpRequestGenerator.generateFromOpenApiJson(
            openApiJson,
            "GET",
            "/api/orders/{id:\\d+}/items/{itemId:int}"
        )
        assertNotNull(http)
        val text = http!!
        assertTrue(text.contains("@id = 42"))
        assertTrue(text.contains("@itemId = 1"))
        assertFalse(text.contains("@id:"))
        assertFalse(text.contains("@itemId:"))
        assertTrue(text.contains("GET {{baseUrl}}/api/orders/{{id}}/items/{{itemId}}"))

        val fallback = HttpRequestGenerator.generateFallbackTemplate("GET", "/api/users/{uid:int}/posts/{slug:[a-z]+}")
        assertTrue(fallback.contains("@uid = 1"))
        assertTrue(fallback.contains("@slug = 1"))
        assertFalse(fallback.contains("@uid:"))
        assertTrue(fallback.contains("GET {{baseUrl}}/api/users/{{uid}}/posts/{{slug}}"))
    }

    @Test
    fun omitsRequestBodyForGetAndHeadAndSanitizesHeaderNewlines() {
        val openApiJson = """
            {
              "openapi": "3.0.3",
              "paths": {
                "/api/probe": {
                  "get": {
                    "parameters": [
                      {
                        "name": "X-Custom",
                        "in": "header",
                        "schema": { "type": "string", "example": "line1\r\nInjected: bad" }
                      }
                    ],
                    "requestBody": {
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "properties": { "ignored": { "type": "string" } }
                          }
                        }
                      }
                    }
                  },
                  "head": {
                    "requestBody": {
                      "content": {
                        "application/json": {
                          "schema": {
                            "type": "object",
                            "properties": { "ignored": { "type": "string" } }
                          }
                        }
                      }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val getHttp = HttpRequestGenerator.generateFromOpenApiJson(openApiJson, "GET", "/api/probe")!!
        assertFalse(getHttp.contains("Content-Type:"))
        assertFalse(getHttp.contains("\"ignored\""))
        assertTrue(getHttp.contains("X-Custom: line1  Injected: bad"))
        assertFalse(getHttp.contains("\nInjected:"))

        val headHttp = HttpRequestGenerator.generateFromOpenApiJson(openApiJson, "HEAD", "/api/probe")!!
        assertFalse(headHttp.contains("Content-Type:"))
        assertFalse(headHttp.contains("\"ignored\""))
    }
}
