package com.boox.day.tasksync

import android.content.Context
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.datastore.AppSettings
import com.boox.day.sync.workerAppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Turning Task Sync on with a service: from the Preferences card, and from Calendar Accounts when a
 * CalDAV account is used for its tasks (owner decision 78). One way, one set of messages.
 */
internal object TaskSyncStart {

    /** The service Task Sync uses now when it is on with another one than [target] (ask before switching, decision 78). */
    fun otherServiceOn(context: Context, target: TaskSyncTarget): TaskSyncTarget? =
        TaskSync.target(context)?.takeIf { TaskSync.isOn(context) && it.key != target.key }

    /**
     * Turns Task Sync on with [target] and runs its first sync (decision 9's rules); a service in use
     * before is turned off first (decision 32: switching while off). Null when it's on, else why
     * not, in plain words. [onSyncing] is called once the turn-on is done and the first sync starts.
     */
    suspend fun turnOn(context: Context, target: TaskSyncTarget, onSyncing: () -> Unit = {}): String? {
        val name = target.shortName
        if (workerAppSettings(context).syncMode != AppSettings.SyncMode.HYBRID) {
            return uiText(R.string.message_task_sync_works_with_cloud_sync_turn_on)
        }
        return try {
            val service = withContext(Dispatchers.IO) { target.service(context) }
            // A server without task lists: nothing to sync with yet (picture E, owner decision 68)
            if (!target.isGoogle && withContext(Dispatchers.IO) { service.lists() }.isEmpty()) {
                uiText(R.string.message_has_no_task_lists_make_one_there_first, name)
            } else {
                if (TaskSync.isOn(context) && TaskSync.target(context)?.key != target.key) TaskSync.turnOff(context)
                if (!TaskSync.isOn(context)) TaskSync.choose(context, target)
                withContext(Dispatchers.IO) { TaskSync.turnOn(context, target, service) }
                onSyncing()
                withContext(Dispatchers.IO) { TaskSyncRun.run(context, changedAt = System.currentTimeMillis()) }
                null
            }
        } catch (e: TaskSyncServiceException.Offline) {
            uiText(R.string.message_no_connection_to_try_again_when_the_tablet, name)
        } catch (e: TaskSyncServiceException.SignInNeeded) {
            if (target.isMicrosoft) uiText(R.string.message_microsoft_needs_you_to_sign_in_again_turn)
            else uiText(R.string.message_refused_the_password_sign_in_again_in_settings_2, name)
        } catch (e: TaskSyncServiceException.NotAvailable) {
            // A work or school account without To Do, or a mailbox outside Microsoft's cloud
            uiText(R.string.message_this_microsoft_account_has_no_microsoft_to_do)
        } catch (e: TaskSyncServiceException) {
            uiText(R.string.message_didn_t_answer_as_expected_try_again_in, name)
        } catch (e: Exception) {
            uiText(R.string.message_task_sync_couldn_t_be_turned_on_try)
        }
    }
}
