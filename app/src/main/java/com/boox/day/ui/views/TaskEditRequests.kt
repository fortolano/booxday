package com.boox.day.ui.views

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.boox.day.R
import com.boox.day.i18n.uiText
import com.boox.day.data.db.Task
import com.boox.day.data.db.TaskEdit
import com.boox.day.data.db.TaskRepository
import com.boox.day.editor.TasksCanvasRefresh
import com.boox.day.ui.SnackConf
import com.boox.day.ui.SnackState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One pending request for the visible page. A late lookup cannot reopen another row. */
internal class TaskEditRequests(private val scope: CoroutineScope, private val repo: TaskRepository) {
    var pending by mutableStateOf<Task?>(null)
        private set
    var typing by mutableStateOf<TaskEdit?>(null)
    var cardEdit: TaskEdit? = null
    private var lookup: Job? = null
    private var saving = false

    fun cancelLookup() {
        lookup?.cancel()
        pending = null
    }

    fun read(task: Task, height: Float, ready: suspend (TaskEdit) -> Unit) {
        cancelLookup()
        pending = task
        lookup = scope.launch {
            try {
                val edit = withContext(Dispatchers.IO) {
                    // The most recent pen-up may still be committing. Never infer
                    // "empty" while it is unsettled, even for an unrecognized row.
                    repo.readForEdit(task, height) ?: run {
                        delay(100)
                        repo.readForEdit(task, height)
                    }
                }
                if (edit != null) ready(edit) else problem()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem()
            } finally {
                if (pending === task && coroutineContext[Job]?.isCancelled != true) pending = null
            }
        }
    }

    // The card can change priority or recurrence in place. Read that version, but never
    // accept more handwriting than was on the row when the card opened.
    fun readCard(task: Task, height: Float, ready: (TaskEdit) -> Unit) {
        val original = cardEdit
        read(task, height) { edit ->
            if (original?.task?.id == task.id && original.ink == edit.ink) ready(edit) else problem()
        }
    }

    fun save(edit: TaskEdit, words: String, height: Float, saved: (Task, String) -> Unit) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                if (withContext(Dispatchers.IO) { repo.saveTypedEdit(edit, words, height) }) {
                    if (typing === edit) typing = null
                    saved(edit.task, words)
                    if (edit.ink.isNotEmpty()) TasksCanvasRefresh.request()
                } else problem()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem()
            } finally {
                saving = false
            }
        }
    }

    private fun problem() {
        SnackState.globalSnackFlow.tryEmit(
            SnackConf(text = uiText(R.string.planner_the_task_changed_or_is_still_saving_please), duration = SnackConf.DURATION_ERROR)
        )
    }
}
