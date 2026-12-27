package app.collab

import app.collab.net.NodeException
import app.collab.net.NodeTransportException
import app.collab.net.QrFormatException
import kotlinx.coroutines.CancellationException

internal fun uiErrorText(error: Throwable?): UiText = when (error) {
    null -> UiText(R.string.error_request_failed, listOf(""))
    is ClientError -> when (error.code) {
        "missing_api_key" -> UiText(R.string.error_no_api_key)
        "not_paired" -> UiText(R.string.error_not_paired)
        "invalid_qr" -> UiText(R.string.node_pair_invalid_qr)
        else -> UiText(R.string.error_request_failed, listOf(error.message.take(200)))
    }
    is QrFormatException -> UiText(R.string.node_pair_invalid_qr)
    is NodeException -> UiText(R.string.error_request_failed, listOf(error.message.take(200)))
    is CancellationException -> UiText(R.string.error_request_failed, listOf(""))
    is IllegalArgumentException -> {
        val message = error.message.orEmpty()
        when {
            message.contains("Message is too long", ignoreCase = true) ->
                UiText(R.string.error_message_too_long)
            message.contains("Unsupported thinking effort", ignoreCase = true) ->
                UiText(R.string.error_unsupported_effort)
            else -> UiText(R.string.error_request_failed, listOf(message.take(200)))
        }
    }
    is IllegalStateException -> if (error.message == "Not paired") {
        UiText(R.string.error_not_paired)
    } else {
        UiText(R.string.error_request_failed, listOf(error.message?.take(200).orEmpty()))
    }
    else -> UiText(
        R.string.error_request_failed,
        listOf(error.message?.take(200)?.ifBlank { error.javaClass.simpleName } ?: error.javaClass.simpleName),
    )
}

internal fun childAgentDetailErrorText(error: Throwable?): UiText = when (error) {
    is NodeException -> {
        if (error.status == 404 || error.code == "not_found" || error.code == "unknown_agent") {
            UiText(R.string.child_agent_not_found)
        } else {
            UiText(R.string.child_agent_load_failed, listOf(error.message.take(200)))
        }
    }
    is NodeTransportException -> UiText(R.string.child_agent_offline)
    else -> uiErrorText(error)
}
