package com.personalvpn.free

import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.personalvpn.free.core.PvVpnService

/**
 * One tap in the notification shade: on / off, without opening the app.
 * If the VPN permission was never granted, the tap opens the app instead of
 * failing silently.
 */
class QsTile : TileService() {

    override fun onStartListening() = refresh()

    override fun onClick() {
        if (PvVpnService.alive) {
            PvVpnService.stop(this)
            refresh()
            return
        }
        if (VpnService.prepare(this) != null) {
            openApp()
            return
        }
        // same lock as the app: no live code, no tunnel — the tile just opens
        // the app so the customer sees why
        if (!com.personalvpn.free.core.Gate.canStart(this)) {
            openApp()
            return
        }
        if (com.personalvpn.free.core.Sources.loadLinks(filesDir).isEmpty() &&
            com.personalvpn.free.core.Subs.links(this).isEmpty() &&
            com.personalvpn.free.core.Prefs.ownLink(this).isBlank()) {
            openApp()
            return
        }
        try {
            PvVpnService.start(this)
        } catch (t: Throwable) {
            // Android 12+ can refuse a background start; the app always can.
            openApp()
            return
        }
        refresh()
    }

    @Suppress("DEPRECATION")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivityAndCollapse(i) }
    }

    private fun refresh() {
        val tile = qsTile ?: return
        tile.state = if (PvVpnService.alive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = "Jungle VPN"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val state = com.personalvpn.free.core.Core.state.value
            tile.subtitle = if (!PvVpnService.alive) "off" else if (state.message.startsWith("Online")) "connected" else "checking"
        }
        runCatching { tile.updateTile() }
    }
}
