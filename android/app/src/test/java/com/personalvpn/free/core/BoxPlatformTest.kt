package com.personalvpn.free.core

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BoxPlatformTest {
    @Test fun socketProtectionFailureIsNotIgnored() {
        val platform = BoxPlatform(ApplicationProvider.getApplicationContext<Context>())
        assertThrows(IllegalStateException::class.java) { platform.autoDetectInterfaceControl(42) }
        platform.protector = { false }
        assertThrows(IllegalStateException::class.java) { platform.autoDetectInterfaceControl(42) }
        var seen = -1
        platform.protector = { seen = it; true }
        platform.autoDetectInterfaceControl(42)
        assertEquals(42, seen)
    }
}
