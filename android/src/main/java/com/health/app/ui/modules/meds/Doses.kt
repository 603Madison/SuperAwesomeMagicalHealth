package com.health.app.ui.modules.meds

import com.health.api.DoseLog
import com.health.app.Container
import com.health.app.attempt
import kotlinx.coroutines.launch

/**
 * Marking a dose, the same wherever it's done (Today, Care, +, Medications): it's sent, then the
 * message that says so offers Undo, so a tap too many can be taken back. On the app's scope, so
 * leaving the screen can't stop it halfway.
 */
object Doses {
    fun mark(c: Container, log: DoseLog, message: String) {
        // Its key, made now: if the server can't be reached it waits in the outbox with the same
        // one, so an answer lost on the way never makes the dose twice.
        val key = com.health.app.sync.QueuedLog.newId()
        c.scope.launch {
            attempt { c.ui.logDose(log, key) }
                .onSuccess { saved ->
                    c.dataChanged()
                    val id = saved.id
                    if (id == null) c.tell(message) else c.tell(message, "Undo") { undo(c, id) }
                }
                .onFailure { e ->
                    val waits = e is Exception && com.health.app.sync.LogOutbox.stopOf(e) != null && c.viewing.value == null
                    if (waits) c.queue(com.health.app.ui.log.Queued.dose(log, message, key, c.zone()), message)
                    else c.tell(e.message ?: "That didn't save")
                }
        }
    }

    /** Takes a mark back off (Undo, or Remove in the history). */
    fun undo(c: Container, id: String, message: String = "Undone") {
        c.scope.launch {
            attempt { c.ui.deleteDose(id) }
                .onSuccess {
                    c.dataChanged()
                    c.tell(message)
                }
                .onFailure { c.tell(it.message ?: "Couldn't undo that") }
        }
    }
}
