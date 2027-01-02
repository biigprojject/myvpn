package com.personalvpn.free.core

/** Track a selected physical network without letting a VPN become its own underlay. */
internal class PhysicalNetworkTracker<T : Any> {
    private var current: T? = null

    @Synchronized fun available(network: T, isVpn: Boolean): Boolean {
        if (isVpn) return false
        current = network
        return true
    }

    @Synchronized fun isCurrent(network: T): Boolean = current == network

    @Synchronized fun lost(network: T): Boolean {
        if (current != network) return false
        current = null
        return true
    }
}
