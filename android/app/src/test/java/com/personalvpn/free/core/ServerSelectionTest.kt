package com.personalvpn.free.core

import android.content.Context
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.personalvpn.free.MainActivity
import com.personalvpn.free.R
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ServerSelectionTest {
    @Test fun upgradeKeepsFreeCacheAndManualChoiceUpdatesSpinner() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val first = "vless://11111111-2222-3333-4444-555555555555@203.0.113.7:443?security=tls&type=tcp#First"
        val second = "vless://11111111-2222-3333-4444-555555555555@203.0.113.8:443?security=tls&type=tcp#Second"
        Prefs.setFreeMode(ctx, true)
        Prefs.setSeenVersion(ctx, 57)
        Prefs.setLastRefresh(ctx, System.currentTimeMillis())
        Prefs.setMode(ctx, ConfigBuilder.MODE_FAST)
        Prefs.setPinnedIndex(ctx, 0)
        Sources.save(ctx.filesDir, listOf(first, second))
        val controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        val activity = controller.get()
        try {
            assertEquals(listOf(first, second), Sources.loadLinks(ctx.filesDir))
            val rows = activity.findViewById<LinearLayout>(R.id.serverList)
            val secondRow = (0 until rows.childCount).map { rows.getChildAt(it) }
                .filterIsInstance<TextView>().first { it.text.toString().contains("Second") }
            secondRow.performClick()
            assertEquals(ConfigBuilder.MODE_STABLE, Prefs.mode(ctx))
            assertEquals(1, Prefs.pinnedIndex(ctx))
            assertEquals(1, activity.findViewById<Spinner>(R.id.pinSpinner).selectedItemPosition)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
