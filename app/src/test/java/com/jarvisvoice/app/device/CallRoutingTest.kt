package com.jarvisvoice.app.device

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Defect 3 regression test: the call-routing decision.
 *
 * 4.21.7 used ACTION_DIAL in both permission branches, so "اتصل بـ…" never
 * actually dialled even with CALL_PHONE granted. [CallRouter.decide] must
 * route to a direct call when permission is granted, ask for the permission
 * when it is merely missing, and only fall back to the dialer when the user
 * explicitly declined the permission.
 */
class CallRoutingTest {

    @Test
    fun permissionGrantedAndFound_directCall() {
        assertEquals(
            CallAction.DIRECT_CALL,
            CallRouter.decide(hasPermission = true, permissionDeclined = false, contactFound = true)
        )
    }

    @Test
    fun noPermissionAndNotDeclined_permissionNeeded() {
        assertEquals(
            CallAction.PERMISSION_NEEDED,
            CallRouter.decide(hasPermission = false, permissionDeclined = false, contactFound = true)
        )
    }

    @Test
    fun permissionDeclined_dialerFallback() {
        assertEquals(
            CallAction.DIALER_FALLBACK,
            CallRouter.decide(hasPermission = false, permissionDeclined = true, contactFound = true)
        )
    }

    @Test
    fun contactNotFound_notFoundRegardlessOfPermission() {
        assertEquals(
            CallAction.NOT_FOUND,
            CallRouter.decide(hasPermission = true, permissionDeclined = false, contactFound = false)
        )
        assertEquals(
            CallAction.NOT_FOUND,
            CallRouter.decide(hasPermission = false, permissionDeclined = false, contactFound = false)
        )
    }

    @Test
    fun declinedButPermissionGranted_directCallWins() {
        // A stale "declined" flag must not downgrade a granted permission.
        assertEquals(
            CallAction.DIRECT_CALL,
            CallRouter.decide(hasPermission = true, permissionDeclined = true, contactFound = true)
        )
    }
}
