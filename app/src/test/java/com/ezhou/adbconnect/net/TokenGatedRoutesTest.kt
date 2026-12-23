package com.ezhou.adbconnect.net

import java.io.ByteArrayInputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class TokenGatedRoutesTest {
    private var served = 0
    private var rejected = 0
    private val routes = TokenGatedRoutes(
        routes = mapOf("GET /enable" to { _ -> served++; HttpResponse(200, JSONObject()) }),
        token = { "secret" },
        onRejected = { rejected++ },
    )

    private fun status(requestLine: String) =
        routes(parseRequest(listOf(requestLine), ByteArrayInputStream(ByteArray(0)))!!).status

    @Test
    fun onlyTheExactTokenIsServed() {
        assertEquals(200, status("GET /enable?token=secret HTTP/1.1"))
        for (query in listOf("", "?token=", "?token=secre", "?token=secrets", "?token=%zz", "?Token=secret")) {
            assertEquals(query, 401, status("GET /enable$query HTTP/1.1"))
        }
        assertEquals(1, served)
        assertEquals(6, rejected)
    }

    @Test
    fun aRouteIsAMethodAndAPath() {
        assertEquals(404, status("POST /enable?token=secret HTTP/1.1"))
        assertEquals(404, status("GET /other?token=secret HTTP/1.1"))
        assertEquals(0, served)
    }
}
