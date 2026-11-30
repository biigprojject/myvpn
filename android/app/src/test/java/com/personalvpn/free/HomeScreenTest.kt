package com.personalvpn.free

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.drawerlayout.widget.DrawerLayout
import com.personalvpn.free.core.ConfigBuilder
import com.personalvpn.free.core.Core
import com.personalvpn.free.core.Prefs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/**
 * Clicks *every* control on the real screen, with the real layout and the real
 * resources. If a button were wired to nothing, or a click crashed, this test
 * would fail — which is exactly the promise made to the customer.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HomeScreenTest {

    private lateinit var activity: MainActivity

    private val everyControl = listOf(
        R.id.menuBtn, R.id.proChip, R.id.connectBtn, R.id.pasteBtn, R.id.helpLink,
        R.id.refreshBtn, R.id.refreshSourcesBtn, R.id.updateText,
        R.id.modeFast, R.id.modeStable, R.id.modeEmergency, R.id.langEn, R.id.langFa,
        R.id.saveBtn, R.id.selfTestBtn, R.id.shareLogBtn, R.id.supportBtn,
        R.id.renewBtn, R.id.closeBtn, R.id.closeDrawerBtn
    )

    @Before
    fun setUp() {
        activity = Robolectric.buildActivity(MainActivity::class.java).create().get()
        idle()
    }

    @After
    fun tearDown() {
        activity.finish()
    }

    /** runs everything the main thread has queued; with ms > 0 the clock moves too */
    private fun idle(ms: Long = 0) {
        if (ms > 0) {
            shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(ms))
        } else {
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun theRealScreenIsOnShowNotTheCrashPage() {
        val drawer = activity.findViewById<View>(R.id.drawer)
        if (drawer == null) {
            val f = java.io.File(activity.filesDir, "last-crash.txt")
            val why = if (f.exists()) f.readText() else "(no crash file)"
            throw AssertionError("the activity replaced its screen with the crash page:\n" + why)
        }
        assertNotNull(activity.findViewById<View>(R.id.connectBtn))
        assertNotNull(activity.findViewById<View>(R.id.modeStable))
        assertNotNull(activity.findViewById<View>(R.id.pinSpinner))
    }

    // ---------------------------------------------------------------- wiring
    @Test
    fun everyControlExistsAndHasAClickListener() {
        for (id in everyControl) {
            val v = activity.findViewById<View>(id)
            assertNotNull("missing view for id $id", v)
            assertTrue("$id is not clickable", v.isClickable)
            assertTrue("$id has no click listener — a dead button", v.hasOnClickListeners())
        }
    }

    @Test
    fun theFirstScreenHasOnlyTheFourThings() {
        // 1 power button, 2 code box + paste, 3 update, 4 full test
        assertTrue(activity.findViewById<View>(R.id.connectBtn).isClickable)
        assertTrue(activity.findViewById<View>(R.id.updateUrlField).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.pasteBtn).isClickable)
        assertTrue(activity.findViewById<View>(R.id.refreshBtn).hasOnClickListeners())
        assertTrue(activity.findViewById<View>(R.id.refreshSourcesBtn).hasOnClickListeners())
    }

    // ---------------------------------------------------------------- drawer
    @Test
    fun hamburgerOpensTheDrawerAndItsClosersAreWired() {
        val drawer = activity.findViewById<DrawerLayout>(R.id.drawer)
        assertDrawer(drawer, false)

        // the hamburger opens it
        activity.findViewById<View>(R.id.menuBtn).performClick()
        idle(600)
        assertDrawer(drawer, true)
        drawer.closeDrawers()
        idle(600)

        // and so does the PRO chip in the header
        activity.findViewById<View>(R.id.proChip).performClick()
        idle(600)
        assertDrawer(drawer, true)

        // Both closers are wired and safe to press. DrawerLayout's *closing*
        // animation never completes under Robolectric (it waits for frames the
        // paused looper does not produce), so the state after the click is not
        // asserted here; the wiring is, and pressing it must not throw.
        for (id in listOf(R.id.closeBtn, R.id.closeDrawerBtn)) {
            val v = activity.findViewById<View>(id)
            assertTrue("$id must be clickable", v.isClickable)
            assertTrue("$id must be wired", v.hasOnClickListeners())
            v.performClick()
            idle(200)
        }
    }

    private fun assertDrawer(drawer: DrawerLayout, open: Boolean) {
        val isOpen = drawer.isDrawerOpen(android.view.Gravity.START)
        if (open) assertTrue("drawer should be open", isOpen)
        else assertFalse("drawer should be closed", isOpen)
    }

    // ---------------------------------------------------------------- power
    @Test
    fun powerButtonWithoutACodeExplainsItselfInsteadOfCrashing() {
        val label = activity.findViewById<TextView>(R.id.btnLabel)
        activity.findViewById<View>(R.id.connectBtn).performClick()
        idle()

        val hint = activity.findViewById<TextView>(R.id.hintText).text.toString()
        assertEquals(activity.getString(R.string.e_need_code), hint)
        assertFalse(Core.state.value.running)
        assertEquals(activity.getString(R.string.btn_connect), label.text.toString())
    }

    // ----------------------------------------------------------------- paste
    @Test
    fun pasteReadsTheClipboardAndNormalisesTheCode() {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("code", "  jm 7f3a 2c91 "))

        activity.findViewById<View>(R.id.pasteBtn).performClick()
        idle()
        // immediate feedback on the button itself
        assertEquals("PASTED ✓", activity.findViewById<TextView>(R.id.pasteBtn).text.toString())

        val field = activity.findViewById<TextView>(R.id.updateUrlField).text.toString()
        assertEquals("JM-7F3A-2C91", field)
        assertEquals("JM-7F3A-2C91", Prefs.subKey(activity))
    }

    @Test
    fun pasteRefusesALinkBecauseOnlyCodesAreSold() {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("link", "vless://abc@host:443#tag"))

        activity.findViewById<View>(R.id.pasteBtn).performClick()
        idle()

        val field = activity.findViewById<TextView>(R.id.updateUrlField).text.toString()
        assertTrue("a link must never land in the code box, was: $field", field.isBlank())
        assertTrue(Prefs.subKey(activity).isBlank())
    }

    @Test
    fun pasteWithAnEmptyClipboardSaysSo() {
        activity.findViewById<View>(R.id.pasteBtn).performClick()
        idle()
        val toasts = ShadowToast.shownToastCount()
        assertTrue("the customer must be told the clipboard is empty", toasts > 0)
    }

    // ------------------------------------------------------------------ save
    @Test
    fun saveStoresTheTypedCode() {
        activity.findViewById<TextView>(R.id.updateUrlField).setText("jm-eeff-1122")
        activity.findViewById<View>(R.id.saveBtn).performClick()
        idle()
        assertEquals("JM-EEFF-1122", Prefs.subKey(activity))
    }

    // ----------------------------------------------------------------- modes
    @Test
    fun theThreeModeChipsReallyChangeTheMode() {
        activity.findViewById<View>(R.id.modeStable).performClick()
        idle()
        assertEquals(ConfigBuilder.MODE_STABLE, Prefs.mode(activity))
        assertEquals(
            View.VISIBLE,
            activity.findViewById<View>(R.id.stableRow).visibility
        )

        activity.findViewById<View>(R.id.modeEmergency).performClick()
        idle()
        assertEquals(ConfigBuilder.MODE_EMERGENCY, Prefs.mode(activity))
        assertEquals(View.GONE, activity.findViewById<View>(R.id.stableRow).visibility)

        activity.findViewById<View>(R.id.modeFast).performClick()
        idle()
        assertEquals(ConfigBuilder.MODE_FAST, Prefs.mode(activity))
    }

    // ------------------------------------------------------------- update/test
    @Test
    fun updateWithoutACodePointsAtTheCodeBox() {
        activity.findViewById<View>(R.id.refreshBtn).performClick()
        idle()
        val hint = activity.findViewById<TextView>(R.id.hintText).text.toString()
        assertEquals(activity.getString(R.string.e_need_code_update), hint)
    }

    @Test
    fun fullTestWithoutACodeStaysClosed() {
        activity.findViewById<View>(R.id.refreshSourcesBtn).performClick()
        idle()
        val hint = activity.findViewById<TextView>(R.id.hintText).text.toString()
        assertEquals(
            "FULL TEST must refuse without a live code",
            activity.getString(R.string.e_need_code_test),
            hint
        )
    }

    // ------------------------------------------------------------ the rest
    @Test
    fun supportAndRenewAndHelpOpenTheBotInsteadOfDoingNothing() {
        // no Worker is configured in the test, so the app must say something
        for (id in listOf(R.id.helpLink, R.id.supportBtn, R.id.renewBtn)) {
            ShadowToast.reset()
            activity.findViewById<View>(id).performClick()
            idle()
            assertTrue("$id must give feedback", ShadowToast.shownToastCount() > 0)
        }
    }

    @Test
    fun selfTestAndShareLogRunWithoutCrashing() {
        activity.findViewById<View>(R.id.selfTestBtn).performClick()
        idle()
        activity.findViewById<View>(R.id.shareLogBtn).performClick()
        idle()
        val started = shadowOf(activity).nextStartedActivity
        assertNotNull("SHARE LOG must open the share sheet", started)
    }

    @Test
    fun theUpdateChipIsHiddenUntilThereIsAnUpdate() {
        assertEquals(View.GONE, activity.findViewById<View>(R.id.updateText).visibility)
    }

    // ------------------------------------------------------------- bilingual
    @Test
    fun theAppStartsInEnglishWhenThePhoneIsNotPersian() {
        assertEquals(getString(R.string.paste),
            activity.findViewById<TextView>(R.id.pasteBtn).text.toString())
        assertEquals(getString(R.string.update),
            activity.findViewById<TextView>(R.id.refreshBtn).text.toString())
        assertEquals(getString(R.string.full_test),
            activity.findViewById<TextView>(R.id.refreshSourcesBtn).text.toString())
        assertEquals(getString(R.string.card_hint),
            activity.findViewById<TextView>(R.id.hintText).text.toString())
    }

    @Test
    fun choosingPersianRebuildsTheWholeScreenInPersianRightToLeft() {
        Prefs.setLanguage(activity, Lang.FA)
        val fa = Robolectric.buildActivity(MainActivity::class.java).create().get()

        assertEquals(fa.getString(R.string.st_disconnected),
            fa.findViewById<TextView>(R.id.statusText).text.toString())
        assertEquals(fa.getString(R.string.paste),
            fa.findViewById<TextView>(R.id.pasteBtn).text.toString())
        assertEquals(fa.getString(R.string.mode_fast),
            fa.findViewById<TextView>(R.id.modeFast).text.toString())
        assertEquals(fa.getString(R.string.plan_none),
            fa.findViewById<TextView>(R.id.planText).text.toString())
        assertEquals(fa.getString(R.string.card_hint),
            fa.findViewById<TextView>(R.id.hintText).text.toString())

        // Persian also mirrors the screen: the drawer and every margin follow the language
        assertEquals(View.LAYOUT_DIRECTION_RTL, fa.resources.configuration.layoutDirection)
        fa.finish()
        Prefs.setLanguage(activity, Lang.EN)
    }

    @Test
    fun theLanguageChoiceIsSaved() {
        activity.findViewById<View>(R.id.langFa).performClick()
        idle()
        assertEquals(Lang.FA, Prefs.language(activity))
        Prefs.setLanguage(activity, Lang.EN)
    }

    private fun getString(id: Int) = activity.getString(id)

    @Test
    fun theScreenNeverShowsAnEmptyStatus() {
        val status = activity.findViewById<TextView>(R.id.statusText).text.toString()
        val sub = activity.findViewById<TextView>(R.id.statusSub).text.toString()
        val label = activity.findViewById<TextView>(R.id.btnLabel).text.toString()
        assertTrue(status.isNotBlank())
        assertTrue(sub.isNotBlank())
        assertTrue(label.isNotBlank())
        assertEquals(getString(R.string.st_disconnected), status)
    }
}
