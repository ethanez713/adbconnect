package com.ezhou.adbconnect.net

import java.security.MessageDigest

/** Dispatches on "METHOD /path". Every route sits behind the token, so an endpoint cannot be added
 * without it. */
internal class TokenGatedRoutes(
    private val routes: Map<String, (HttpRequest) -> HttpResponse>,
    private val token: () -> String,
    private val onRejected: () -> Unit,
) : (HttpRequest) -> HttpResponse {

    override fun invoke(request: HttpRequest): HttpResponse {
        val route = routes["${request.method} ${request.path}"] ?: return errorResponse(404, "not found")
        val offered = request.query["token"]
        if (offered == null || !constantTimeEquals(offered, token())) {
            onRejected()
            return errorResponse(401, "bad token")
        }
        return route(request)
    }

    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
