package com.boox.day.diagnostics

import com.boox.day.BuildConfig

/**
 * The app's log, used everywhere in place of android.util.Log (same calls).
 *
 * Debug and verbose lines are written only in debug builds: they can hold handwriting, AI answers and
 * other user content, and a release build must not put that in the tablet's system log, where BOOX's
 * own log tools can collect it and the crash report reads it. Info, warning and error lines always go
 * through, so they must never carry user content (see CLAUDE.md).
 *
 * The release shrinker (R8) used to strip debug and verbose lines; since 1.1.3 release builds are not
 * shrunk (owner, 8 Dec 2026, after R8's full mode broke AI and Brief Me), so this does it instead.
 */
object Log {
    @JvmStatic fun d(tag: String?, msg: String?): Int =
        if (BuildConfig.DEBUG) android.util.Log.d(tag, msg ?: "null") else 0

    @JvmStatic fun d(tag: String?, msg: String?, tr: Throwable?): Int =
        if (BuildConfig.DEBUG) android.util.Log.d(tag, msg ?: "null", tr) else 0

    @JvmStatic fun v(tag: String?, msg: String?): Int =
        if (BuildConfig.DEBUG) android.util.Log.v(tag, msg ?: "null") else 0

    @JvmStatic fun v(tag: String?, msg: String?, tr: Throwable?): Int =
        if (BuildConfig.DEBUG) android.util.Log.v(tag, msg ?: "null", tr) else 0

    @JvmStatic fun i(tag: String?, msg: String?): Int = android.util.Log.i(tag, msg ?: "null")

    @JvmStatic fun i(tag: String?, msg: String?, tr: Throwable?): Int = android.util.Log.i(tag, msg ?: "null", tr)

    @JvmStatic fun w(tag: String?, msg: String?): Int = android.util.Log.w(tag, msg ?: "null")

    @JvmStatic fun w(tag: String?, msg: String?, tr: Throwable?): Int = android.util.Log.w(tag, msg ?: "null", tr)

    @JvmStatic fun w(tag: String?, tr: Throwable?): Int = android.util.Log.w(tag, tr)

    @JvmStatic fun e(tag: String?, msg: String?): Int = android.util.Log.e(tag, msg ?: "null")

    @JvmStatic fun e(tag: String?, msg: String?, tr: Throwable?): Int = android.util.Log.e(tag, msg ?: "null", tr)
}
