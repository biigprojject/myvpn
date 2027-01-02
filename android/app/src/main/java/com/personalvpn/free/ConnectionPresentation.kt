package com.personalvpn.free

/** UI labels describe verification, not merely whether the VPN service is running. */
internal enum class ConnectionPresentation { CONNECTING, CONNECTED, LIMITED, DISCONNECTED }

internal fun connectionPresentation(
    running: Boolean, busy: Boolean, message: String
): ConnectionPresentation = when {
    busy -> ConnectionPresentation.CONNECTING
    running && message.startsWith("Online") -> ConnectionPresentation.CONNECTED
    running && message == "Checking connection…" -> ConnectionPresentation.CONNECTING
    running -> ConnectionPresentation.LIMITED
    else -> ConnectionPresentation.DISCONNECTED
}
