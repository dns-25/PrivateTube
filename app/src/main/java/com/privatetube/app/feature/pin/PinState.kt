package com.privatetube.app.feature.pin

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * Whether the PIN has been entered since the app was started or last left. It lives outside the Activity, so a
 * re-created Activity does not ask again, but leaving the app ([lock]) does.
 */
object PinState {
    var unlocked by mutableStateOf(false)

    private var keepUnlockedOnce = false

    fun lock() { unlocked = false }

    /** Before the app re-creates its own screen on purpose (language change): the next stop must not lock. */
    fun keepUnlockedForRecreate() { keepUnlockedOnce = true }

    /** True once after [keepUnlockedForRecreate]; the flag is cleared by reading it. */
    fun consumeKeepUnlocked(): Boolean = keepUnlockedOnce.also { keepUnlockedOnce = false }
}
