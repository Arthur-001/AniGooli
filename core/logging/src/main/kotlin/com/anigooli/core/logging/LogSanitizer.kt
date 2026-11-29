package com.anigooli.core.logging

/**
 * Redacts potentially sensitive credentials (Bearer tokens, cookies, Authorization headers,
 * token/secret query parameters, external IPv4 addresses, and email addresses) before any log
 * message is persisted to disk.
 */
object LogSanitizer {
    private val bearerRegex = Regex("""(?i)\bBearer\s+[A-Za-z0-9\-._~+/]+=*""")
    private val headerRegex = Regex("""(?im)^(\s*(?:Authorization|Cookie|Set-Cookie|X-Api-Key)\s*[:=]\s*).*$""")
    private val queryParamRegex = Regex(
        """(?i)([?&](?:access_token|token|refresh_token|secret|api_key|key|code)=)[^&\s]+"""
    )
    private val jsonTokenRegex = Regex(
        """(?i)("(?:access_token|refresh_token|token|client_secret|password)"\s*:\s*)"[^"]*""""
    )
    private val ipv4Regex = Regex("""\b(?!127\.0\.0\.1\b|0\.0\.0\.0\b)(?:\d{1,3}\.){3}\d{1,3}\b""")
    private val emailRegex = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")

    fun sanitize(input: String): String {
        if (input.isEmpty()) return input
        var result = bearerRegex.replace(input, "Bearer [REDACTED]")
        result = headerRegex.replace(result, "$1[REDACTED]")
        result = queryParamRegex.replace(result, "$1[REDACTED]")
        result = jsonTokenRegex.replace(result, "$1\"[REDACTED]\"")
        result = ipv4Regex.replace(result, "[IP_REDACTED]")
        result = emailRegex.replace(result, "[EMAIL_REDACTED]")
        return result
    }
}
