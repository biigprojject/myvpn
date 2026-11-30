package com.personalvpn.free.core

import android.content.Context
import java.io.File

/**
 * The one place that answers "may this phone start the tunnel?".
 *
 * Rules (this is what makes the app paid-only):
 *   1. no code                     -> NO
 *   2. the seller's server never
 *      confirmed this code          -> NO   (so a random typed code is useless)
 *   3. last confirmation older than [GRACE_MS] -> NO  (a revoked code dies
 *      even when the phone has been offline for days)
 *   4. no configs for this code    -> NO
 *   5. plan expired / revoked      -> NO
 *
 * Everything that can start a tunnel (the big button, the quick-settings tile)
 * asks this object first, so there is no back door.
 */
object Gate {

    /** how long an offline phone may keep working on its last real check */
    const val GRACE_MS = 3L * 24 * 3600 * 1000

    const val OK = "ok"
    const val NO_CODE = "nocode"
    const val NEVER_VERIFIED = "unverified"
    const val STALE = "stale"
    const val NO_LIST = "nolist"
    const val REVOKED = "revoked"
    const val EXPIRED = "expired"

    fun listFile(ctx: Context) = File(ctx.filesDir, "candidates.json")

    fun hasList(ctx: Context): Boolean {
        val code = Prefs.subKey(ctx)
        if (code.isBlank()) return false
        // configs downloaded with another code never count
        if (Prefs.listCode(ctx).isNotBlank() && Prefs.listCode(ctx) != code) return false
        return try {
            val f = listFile(ctx)
            f.exists() && f.length() > 40
        } catch (e: Exception) {
            false
        }
    }

    fun state(ctx: Context): String {
        // free era: no subscription lock — the app is free for everyone
        if (Prefs.freeMode(ctx)) return OK
        val code = Prefs.subKey(ctx)
        if (code.isBlank()) return NO_CODE
        if (Prefs.planState(ctx) == REVOKED) return REVOKED
        if (Prefs.planState(ctx) == EXPIRED) return EXPIRED
        val ok = Prefs.verifiedAt(ctx)
        if (ok <= 0L) return NEVER_VERIFIED
        if (System.currentTimeMillis() - ok > GRACE_MS) return STALE
        if (!hasList(ctx) && Prefs.ownLink(ctx).isBlank()) return NO_LIST
        return OK
    }

    fun canStart(ctx: Context): Boolean = state(ctx) == OK

    /** wipes everything that belongs to a code — called when the code changes */
    fun forget(ctx: Context, code: String) {
        Prefs.setListCode(ctx, code)
        Prefs.setVerifiedAt(ctx, 0L)
        Prefs.setPlanState(ctx, "")
        Prefs.setLastRefresh(ctx, 0L)
        runCatching { listFile(ctx).delete() }
    }
}
