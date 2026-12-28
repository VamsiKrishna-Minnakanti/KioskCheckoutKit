package io.kioskcheckoutkit.android.controller

import io.kioskcheckoutkit.core.statemachine.KioskCheckoutEngine
import io.kioskcheckoutkit.core.statemachine.KioskEvent
import io.kioskcheckoutkit.core.statemachine.KioskState
import io.kioskcheckoutkit.core.statemachine.KioskTransition
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Jetpack Compose-ready state holder bridging [KioskCheckoutEngine] to Android UI layers.
 * Observe [state] with `collectAsStateWithLifecycle()` in Compose screens.
 */
class KioskCheckoutController(
    private val engine: KioskCheckoutEngine = KioskCheckoutEngine()
) {
    val state: StateFlow<KioskState> = engine.state
    val transitions: SharedFlow<KioskTransition> = engine.transitions

    suspend fun dispatch(event: KioskEvent): KioskTransition = engine.send(event)
}
