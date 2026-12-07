package com.aura.aura_ui.voice.live

import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * Typed failure classification for Gemini Live WebSocket, REST model discovery, mic capture,
 * audio playback, and in-session tool execution.
 *
 * Contract: never fall back silently to STT/TTS or offline engines when Gemini Live encounters a
 * failure; surface the exact actionable state cleanly in both Tamil and English.
 */
enum class LiveErrorKind(val retryable: Boolean) {
    NO_API_KEY(retryable = false),
    OFFLINE_OR_UNREACHABLE(retryable = true),
    MIC_PERMISSION_DENIED(retryable = false),
    AUDIO_INIT_FAILED(retryable = true),
    AUTH_FAILED(retryable = false),
    QUOTA_EXHAUSTED(retryable = true),
    MODEL_UNSUPPORTED(retryable = false),
    WEBSOCKET_DISCONNECTED(retryable = true),
    SESSION_EXPIRED(retryable = true),
    TOOL_EXECUTION_FAILED(retryable = true),
    PROTOCOL_ERROR(retryable = true),
}

data class LiveFailure(
    val kind: LiveErrorKind,
    val technicalDetail: String,
    val userMessageEn: String,
    val userMessageTa: String,
    val retryable: Boolean = kind.retryable,
    val httpCode: Int? = null,
) {
    fun localizedMessage(tamil: Boolean): String = if (tamil) userMessageTa else userMessageEn
}

object LiveErrorClassifier {

    fun noApiKey(): LiveFailure = LiveFailure(
        kind = LiveErrorKind.NO_API_KEY,
        technicalDetail = "missing_gemini_api_key",
        userMessageEn = "Gemini Live requires a Gemini API key in Settings → API keys.",
        userMessageTa = "Gemini Live பயன்படுத்த Settings → API keys-ல் Gemini API key சேர்க்கவும்.",
    )

    fun micPermissionDenied(): LiveFailure = LiveFailure(
        kind = LiveErrorKind.MIC_PERMISSION_DENIED,
        technicalDetail = "record_audio_permission_denied",
        userMessageEn = "Microphone permission is required for Gemini Live voice conversations.",
        userMessageTa = "Gemini Live குரல் உரையாடலுக்கு Microphone அனுமதி தேவை.",
    )

    fun audioInitFailed(detail: String): LiveFailure = LiveFailure(
        kind = LiveErrorKind.AUDIO_INIT_FAILED,
        technicalDetail = detail,
        userMessageEn = "Couldn't start phone microphone or audio playback ($detail). Please retry.",
        userMessageTa = "போன் மைக்ரோஃபோன் அல்லது ஆடியோ இயக்க முடியவில்லை ($detail). மீண்டும் முயற்சிக்கவும்.",
    )

    fun modelUnsupported(detail: String): LiveFailure = LiveFailure(
        kind = LiveErrorKind.MODEL_UNSUPPORTED,
        technicalDetail = detail,
        userMessageEn = "Your Gemini API key does not expose a supported Gemini Live audio model ($detail).",
        userMessageTa = "உங்கள் Gemini API key-ல் Gemini Live ஆடியோ மாடல் கிடைக்கவில்லை ($detail).",
    )

    fun classifyApiError(
        code: Int?,
        status: String?,
        message: String,
    ): LiveFailure {
        val statusUpper = status.orEmpty().uppercase()
        val msgLower = message.lowercase()
        val combined = "$statusUpper $msgLower"
        return when {
            code == 401 || code == 403 ||
                "api_key_invalid" in combined ||
                "permission_denied" in combined ||
                "unauthenticated" in combined ||
                "api key" in msgLower && ("invalid" in msgLower || "expired" in msgLower) -> LiveFailure(
                kind = LiveErrorKind.AUTH_FAILED,
                technicalDetail = "api_${code ?: 0}_${status ?: "auth"}: $message",
                userMessageEn = "Gemini API authentication failed. Check your API key in Settings.",
                userMessageTa = "Gemini API key தவறானது அல்லது காலாவதியானது. Settings-ல் சரிபார்க்கவும்.",
                httpCode = code,
            )

            code == 429 ||
                "resource_exhausted" in combined ||
                "quota" in msgLower ||
                "rate limit" in msgLower ||
                "billing" in msgLower -> LiveFailure(
                kind = LiveErrorKind.QUOTA_EXHAUSTED,
                technicalDetail = "api_${code ?: 429}_${status ?: "quota"}: $message",
                userMessageEn = "Gemini Live quota or billing limit reached. Please check quota or retry shortly.",
                userMessageTa = "Gemini Live quota/பில்லிங் வரம்பு முடிந்தது. சற்று நேரத்தில் மீண்டும் முயற்சிக்கவும்.",
                httpCode = code ?: 429,
            )

            code == 404 ||
                "not_found" in combined ||
                ("not found" in msgLower && "model" in msgLower) ||
                ("not supported" in msgLower && ("bidigeneratecontent" in msgLower || "live" in msgLower || "model" in msgLower)) -> LiveFailure(
                kind = LiveErrorKind.MODEL_UNSUPPORTED,
                technicalDetail = "api_${code ?: 404}_${status ?: "not_found"}: $message",
                userMessageEn = "Selected Gemini Live model is unavailable for this API key.",
                userMessageTa = "தேர்ந்தெடுத்த Gemini Live மாடல் இந்த API key-க்கு கிடைக்கவில்லை.",
                httpCode = code ?: 404,
            )

            "session" in msgLower && ("expired" in msgLower || "timeout" in msgLower || "deadline" in msgLower) -> LiveFailure(
                kind = LiveErrorKind.SESSION_EXPIRED,
                technicalDetail = "session_expired: $message",
                userMessageEn = "Gemini Live session expired. Tap Start Live to reconnect.",
                userMessageTa = "Gemini Live அமர்வு காலாவதியானது. மீண்டும் தொடரவும்.",
                httpCode = code,
            )

            else -> LiveFailure(
                kind = LiveErrorKind.PROTOCOL_ERROR,
                technicalDetail = "api_${code ?: 0}_${status ?: "error"}: $message",
                userMessageEn = "Gemini Live error: ${message.ifBlank { status ?: "protocol error" }.take(140)}",
                userMessageTa = "Gemini Live பிழை: ${message.ifBlank { status ?: "protocol error" }.take(140)}",
                httpCode = code,
            )
        }
    }

    fun classifyThrowable(
        t: Throwable?,
        httpCode: Int? = null,
        bodySnippet: String? = null,
    ): LiveFailure {
        val body = bodySnippet?.takeIf { it.isNotBlank() }
        if (httpCode != null && httpCode >= 400) {
            return classifyApiError(httpCode, null, body ?: t?.message.orEmpty())
        }
        val msg = t?.message.orEmpty()
        return when {
            t is UnknownHostException || t is ConnectException || t is SocketTimeoutException || t is SSLException ||
                msg.contains("Unable to resolve host", ignoreCase = true) ||
                msg.contains("Network is unreachable", ignoreCase = true) ||
                msg.contains("Software caused connection abort", ignoreCase = true) -> LiveFailure(
                kind = LiveErrorKind.OFFLINE_OR_UNREACHABLE,
                technicalDetail = "${t?.javaClass?.simpleName ?: "Network"}: $msg",
                userMessageEn = "Internet connection lost or Gemini Live unreachable. Check network and retry.",
                userMessageTa = "இணைய இணைப்பு துண்டிக்கப்பட்டது அல்லது Gemini Live கிடைக்கவில்லை. நெட்வொர்க்கை சரிபார்க்கவும்.",
                httpCode = httpCode,
            )
            msg.contains("401") || msg.contains("403") -> classifyApiError(401, null, msg)
            msg.contains("429") -> classifyApiError(429, null, msg)
            else -> LiveFailure(
                kind = LiveErrorKind.WEBSOCKET_DISCONNECTED,
                technicalDetail = "${t?.javaClass?.simpleName ?: "Close"}: ${msg.ifBlank { body.orEmpty() }}",
                userMessageEn = "Gemini Live WebSocket disconnected. Tap Listen to reconnect.",
                userMessageTa = "Gemini Live இணைப்பு துண்டிக்கப்பட்டது. மீண்டும் இணைக்க Listen தட்டவும்.",
                httpCode = httpCode,
            )
        }
    }
}
