package com.adamsbuilds.valflix.accounts

/** [SLOW_DOWN]: still waiting, and the service asked for slower polling (the wait grows 5 seconds each time). */
enum class PollResult { PENDING, SLOW_DOWN, DONE, FAILED }

/** Everything the link dialog needs to show a code + QR and poll until the user approves. */
data class DeviceCode(
    val userCode: String,
    val verifyUrl: String,
    val intervalSec: Int,
    val expiresInSec: Int,
    /** Page with the code already filled in where the site supports it (used for the QR code). */
    val qrUrl: String = verifyUrl,
    /** Why the last poll failed, in plain words, when the service told us. */
    val failureReason: () -> String? = { null },
    val poll: suspend () -> PollResult,
)

enum class CodeStyle { PATH, QUERY, PIN }

/** The sign-in page with the code pre-filled, where the service gives or accepts one. */
fun completeUrl(payload: org.json.JSONObject?, code: String, fallback: String, style: CodeStyle): String {
    if (payload != null) {
        for (k in listOf("verification_uri_complete", "verification_url_complete", "direct_verification_url", "user_url")) {
            val v = payload.optString(k)
            if (v.startsWith("http")) return v.trim()
        }
    }
    val base = (payload?.optString("verification_uri")?.takeIf { it.startsWith("http") }
        ?: payload?.optString("verification_url")?.takeIf { it.startsWith("http") }
        ?: fallback).trim().trimEnd('/')
    if (code.isBlank() || base.contains(code)) return base
    val sep = if ('?' in base) "&" else "?"
    return when (style) {
        CodeStyle.PATH -> "$base/$code"
        CodeStyle.QUERY -> "${base}${sep}code=$code"
        CodeStyle.PIN -> "${base}${sep}pin=$code"
    }
}

/** Something that can be linked from Settings: either by device code or by pasting an API key. */
interface Linkable {
    val id: String
    val name: String
    val linked: Boolean
    /** Short status line for Settings, e.g. "adam · Premium until 2027-01-02". */
    suspend fun status(): String?
    fun unlink()
    /** Still linked here, but the service no longer accepts the sign-in: it needs linking again. */
    val needsRelink: Boolean get() = false
}

interface DeviceLinkable : Linkable {
    /** False when code linking isn't set up for this build; Settings then asks for an API key. */
    val codeLinking: Boolean get() = true
    suspend fun startDeviceLink(): DeviceCode?
}

interface KeyLinkable : Linkable {
    /** Where the user finds their key. */
    val keyUrl: String
    /** Saves and checks the key; returns an error message or null when it worked. */
    suspend fun linkWithKey(key: String): String?
}
