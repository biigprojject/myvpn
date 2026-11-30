package com.personalvpn.free

import android.content.Context
import android.content.res.Configuration
import com.personalvpn.free.core.Prefs
import java.util.Locale

/**

 * Two languages, one switch.

 * The choice lives in SharedPreferences ("en" or "fa"). If the customer never
 * touches the switch, the phone's own language decides: a Persian phone opens in
 * Persian, everything else opens in English.

 * The locale is applied in Activity.attachBaseContext, so every string in the
 * layout AND every string built in Kotlin comes from values/ or values-fa/.
 * Persian also flips the layout direction, because every margin in the layout is
 * written with start/end (never left/right) exactly so it can mirror.
 */
object Lang {
    const val EN = "en"
    const val FA = "fa"

    fun current(ctx: Context): String {
        val saved = Prefs.language(ctx)
        if (saved.isNotBlank()) return saved
        return if (Locale.getDefault().language == FA) FA else EN
    }

    fun save(ctx: Context, tag: String) {
        Prefs.setLanguage(ctx, if (tag == FA) FA else EN)
    }

    /** wraps a base context with the chosen locale + layout direction */
    fun wrap(base: Context): Context {
        val loc = Locale.forLanguageTag(current(base))
        val cfg = Configuration(base.resources.configuration)
        cfg.setLocale(loc)
        cfg.setLayoutDirection(loc)
        return base.createConfigurationContext(cfg)
    }
}
