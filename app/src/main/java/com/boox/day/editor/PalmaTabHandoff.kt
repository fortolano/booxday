package com.boox.day.editor

import android.view.SurfaceControl
import androidx.annotation.RequiresApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

internal fun usePalmaTabHandoff(
    model: String?,
    previousMemos: Boolean?,
    memos: Boolean,
    androidPen: Boolean
): Boolean = model == "Palma3" && !androidPen && previousMemos != null && previousMemos != memos

/**
 * The old pen layer is closed and this canvas owns the next post. Start the existing e-ink
 * settling interval at Android presentation. That callback cannot measure physical ink.
 * A late callback only completes its own signal, never a newer tab's pen session.
 */
@RequiresApi(35)
internal suspend fun DrawCanvas.postPalmaTabFrame(): Boolean {
    val presented = CompletableDeferred<Unit>()
    val transaction = SurfaceControl.Transaction()
    transaction.addTransactionCompletedListener(context.mainExecutor) { presented.complete(Unit) }
    try {
        applyTransactionToFrame(transaction) // The SurfaceView takes ownership on success.
    } catch (_: IllegalStateException) {
        // The surface was destroyed. Let the existing surface recovery reopen the pen.
        transaction.close()
        return false
    }
    if (!drawCanvasToView(null)) return false
    // Some firmware may omit the callback. Bound the wait so the pen cannot stay disabled.
    withTimeoutOrNull(75L) { presented.await() }
    return true
}
