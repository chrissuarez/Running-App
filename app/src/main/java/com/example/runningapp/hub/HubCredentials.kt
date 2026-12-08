package com.example.runningapp.hub

/**
 * Where the Home hub is and this app's Cloudflare Access service token (spec #15, #564:
 * Auth). [hubAddress] is `https://host` with no trailing slash; the token's two halves go out as the
 * `CF-Access-Client-Id` and `CF-Access-Client-Secret` headers, only ever to that address.
 */
data class HubCredentials(val hubAddress: String, val clientId: String, val clientSecret: String) {
    /** Never prints the secret (logs, crash reports). */
    override fun toString() = "HubCredentials($hubAddress, $clientId, secret hidden)"
}

/** What the settings form or a QR code gave: [Ok] to save, or [Invalid] with what to fix. */
sealed interface CredentialsInput {
    data class Ok(val credentials: HubCredentials) : CredentialsInput
    data class Invalid(val message: String) : CredentialsInput
}

/**
 * Reads the hub address field and the pasted token (or a scanned QR code's text) into credentials.
 *
 * The token text holds the two headers as Cloudflare shows them, one per line:
 * ```
 * CF-Access-Client-Id: <id>.access
 * CF-Access-Client-Secret: <secret>
 * ```
 * `=` works in place of `:`, and the JSON form (`{"cf-access-client-id": "...", "cf-access-client-secret": "..."}`)
 * is read too. A line that is an `https://` address sets the hub address, so one QR code can carry all
 * three (docs/hub-sync-v1.md, "Gym app credentials", which the Running app follows); it wins over [address]. An address typed without a
 * scheme gets `https://`; `http://` is refused, since the secret must never travel in the clear.
 */
fun credentialsInput(address: String, token: String): CredentialsInput {
    val fromToken = token.lines().map { it.trim() }.firstOrNull { it.startsWith("https://", ignoreCase = true) || it.startsWith("http://", ignoreCase = true) }
    val typed = (fromToken ?: address).trim()
    if (typed.isEmpty()) return CredentialsInput.Invalid("Enter the hub address, e.g. https://stronger-sync.example.com")
    if (typed.startsWith("http://", ignoreCase = true)) return CredentialsInput.Invalid("The hub address must start with https://")
    val rest = (if (typed.startsWith("https://", ignoreCase = true)) typed.substring("https://".length) else typed).trimEnd('/')
    val hubAddress = "https://$rest"
    val host = try {
        java.net.URI(hubAddress).host
    } catch (e: java.net.URISyntaxException) {
        null
    }
    if (host.isNullOrEmpty() || "://" in rest) return CredentialsInput.Invalid("That hub address is not valid")
    val id = tokenPart(token, "id") ?: return CredentialsInput.Invalid("The token has no CF-Access-Client-Id line")
    val secret = tokenPart(token, "secret") ?: return CredentialsInput.Invalid("The token has no CF-Access-Client-Secret line")
    if (!looksLikeClientSecret(secret)) return CredentialsInput.Invalid("The secret looks wrong: check the paste")
    return CredentialsInput.Ok(HubCredentials(hubAddress, id, secret))
}

/**
 * A Cloudflare Access service-token client secret is a fixed-length run of ASCII letters, digits, `_` and `-`: the
 * hub's real tokens are 54 long, and 64 (Cloudflare's hex form) is accepted too so a new token is not locked
 * out. Anything else (a stray character from the paste, a cut-off copy) cannot sign in, so it is refused
 * before saving or sending. The pasted text is already split on whitespace by [credentialsInput], so only
 * the shape is checked here.
 */
internal fun looksLikeClientSecret(secret: String): Boolean = CLIENT_SECRET_SHAPE.matches(secret)

private val CLIENT_SECRET_SHAPE = Regex("[0-9A-Za-z_-]{54}|[0-9A-Za-z_-]{64}")

/** The value after `cf-access-client-<part>` (header, `key=value` or JSON form), or null. */
private fun tokenPart(text: String, part: String): String? =
    Regex("\"?cf-access-client-$part\"?\\s*[:=]\\s*\"?([^\"\\s,}]+)", RegexOption.IGNORE_CASE)
        .find(text)?.groupValues?.get(1)
