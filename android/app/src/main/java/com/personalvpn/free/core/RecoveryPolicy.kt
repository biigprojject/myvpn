package com.personalvpn.free.core

/** Small deterministic policy; connectivity is established only by the probes. */
internal class RecoveryPolicy(private val preferred: String) {
    private val encrypted = listOf("cf", "google", "quad9")
    private val order = if (preferred == "local") emptyList() else
        listOf(preferred.takeIf { it in encrypted } ?: "cf") +
            encrypted.filter { it != (preferred.takeIf { v -> v in encrypted } ?: "cf") }
    private var dnsIndex = 0
    private var failures = 0
    private var scanOffset = 0
    private var scanned = 0
    private var cycleComplete = false

    val resolver: String get() = if (order.isEmpty()) "local" else order[dnsIndex]

    /** Rotate only within tunneled encrypted DNS; never silently downgrade. */
    fun nextResolver(): String? {
        if (dnsIndex + 1 >= order.size) return null
        dnsIndex++
        return resolver
    }

    fun newServer() { dnsIndex = 0 }
    fun healthy() { failures = 0 }
    fun failed(): Boolean { failures++; return failures >= 2 }
    fun clearFailures() { failures = 0 }

    /** A bounded scan still visits every candidate across repeated attempts. */
    fun scanBatch(tags: List<String>, limit: Int = 8): List<String> {
        if (tags.isEmpty() || limit <= 0) return emptyList()
        val start = scanOffset % tags.size
        val count = minOf(limit, tags.size)
        val batch = (0 until count).map { tags[(start + it) % tags.size] }
        scanOffset = (start + count) % tags.size
        scanned += count
        if (scanned >= tags.size) { cycleComplete = true; scanned = 0 }
        return batch
    }
    fun consumeScanCycle(): Boolean = cycleComplete.also { cycleComplete = false }
}
