package com.anigooli.core.logging

/**
 * Redacts potentially sensitive credentials (Bearer tokens, cookies, Authorization headers,
 * and token/secret query parameters) before any log message is persisted to disk.
 */
object LogSanitizer {
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9\-._~+/]+=*""")
    private val headerRegex = Regex("""(?im)^(\s*(?:Authorization|Cookie|Set-Cookie|X-Api-Key)\s*[:=]\s*).*$""")
    private val queryParamRegex = Regex("""(?i)([?&](?:access_token|token|refresh_token|secret|api_key|key)=)[^&\s]+""")
    private val jsonTokenRegex = Regex("""(?i)("(?:access_token|refresh_token|token|client_secret|password)"\s*:\s*)"[^"]*"""")

    fun sanitize(input: String): String {
        if (input.isEmpty()) return input
        var result = bearerRegex.replace(input, "Bearer [REDACTED]")
        result = headerRegex.replace(result, "$1[REDACTED]")
        result = queryParamRegex.replace(result, "$1[REDACTED]")
        result = jsonTokenRegex.replace(result, "$1\"[REDACTED]\"")
        return result
    }
}
