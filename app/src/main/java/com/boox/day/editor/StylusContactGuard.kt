package com.boox.day.editor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Contact lasts until the SDK delivers the completed stroke, regardless of its duration.
 * Ownership prevents a detached or late callback from another canvas releasing a live contact.
 */
internal class StylusContactGuard {
    private var owner: String? = null
    private val contact = MutableStateFlow(false)
    val active = contact.asStateFlow()

    val isActive: Boolean get() = contact.value

    @Synchronized fun begin(canvasOwner: String) {
        owner = canvasOwner
        contact.value = true
    }

    @Synchronized fun end(canvasOwner: String): Boolean {
        if (owner != canvasOwner) return false
        owner = null
        contact.value = false
        return true
    }
}
