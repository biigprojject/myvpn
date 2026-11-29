package com.personalvpn.free.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Everything the UI shows. The service writes, the activity reads. */
data class CoreState(
    val running: Boolean = false,
    val busy: Boolean = false,
    val message: String = "آماده",
    val mode: String = ConfigBuilder.MODE_FAST,
    val outbound: String = "",
    val protocol: String = "",
    val delayMs: Long = 0,
    val exitIp: String = "",
    val upSpeed: Long = 0,
    val downSpeed: Long = 0,
    val totalUp: Long = 0,
    val totalDown: Long = 0,
    val logs: List<String> = emptyList()
)

object Core {
    private val _state = MutableStateFlow(CoreState())
    val state: StateFlow<CoreState> = _state.asStateFlow()

    fun update(block: (CoreState) -> CoreState) {
        _state.value = block(_state.value)
    }

    fun log(line: String) {
        val stamped = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + line
        _state.value = _state.value.copy(logs = (_state.value.logs + stamped).takeLast(60))
    }
}
