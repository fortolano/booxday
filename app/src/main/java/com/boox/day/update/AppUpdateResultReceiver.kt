package com.boox.day.update

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.diagnostics.Log

/**
 * The install session's result (Oct 2026, see [AppUpdateInstaller]). Android asking for the user's
 * confirmation arrives here as STATUS_PENDING_USER_ACTION with the screen to show; BooxDay is in
 * front, so it may open it. On success Android has already stopped the app.
 */
class AppUpdateResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.i(TAG, "Install status $status ${detail.orEmpty()}")
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(Intent.EXTRA_INTENT)
                }
                if (confirm == null) {
                    AppUpdateGate.fail(uiText(R.string.message_the_update_couldn_t_be_installed))
                    return
                }
                try {
                    context.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    Log.e(TAG, "Could not show the install confirmation: ${e.message}")
                    AppUpdateGate.fail(uiText(R.string.message_the_update_couldn_t_be_installed))
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> AppUpdateGate.fail(messageFor(status))
        }
    }

    private fun messageFor(status: Int): String = when (status) {
        PackageInstaller.STATUS_FAILURE_ABORTED -> uiText(R.string.message_the_update_was_cancelled)
        PackageInstaller.STATUS_FAILURE_STORAGE -> uiText(R.string.message_not_enough_storage_to_install_the_update_free)
        PackageInstaller.STATUS_FAILURE_BLOCKED -> uiText(R.string.message_installing_updates_is_blocked_on_this_tablet)
        PackageInstaller.STATUS_FAILURE_CONFLICT,
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE,
        PackageInstaller.STATUS_FAILURE_INVALID -> uiText(R.string.message_this_update_can_t_be_installed_over_your)
        else -> uiText(R.string.message_the_update_couldn_t_be_installed)
    }

    private companion object {
        const val TAG = "AppUpdateResult"
    }
}
