package ru.scooblydoon.thunbudget

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationHistoryRuleRefreshGateTest {

    @Test
    fun successfulInitialRefreshPreventsTimeBasedOrPerNotificationReloads() {
        val gate = NotificationHistoryRuleRefreshGate()

        assertFalse(gate.isLoaded())
        assertTrue(gate.tryBeginRefresh())
        assertFalse(gate.tryBeginRefresh())

        gate.finishRefresh(successfully = true)

        assertTrue(gate.isLoaded())
        repeat(100) {
            assertFalse("A successful initial hydration must not be repeated", gate.tryBeginRefresh())
        }
    }

    @Test
    fun failedInitialRefreshCanBeRetriedByTheNextNotification() {
        val gate = NotificationHistoryRuleRefreshGate()

        assertTrue(gate.tryBeginRefresh())
        gate.finishRefresh(successfully = false)

        assertFalse(gate.isLoaded())
        assertTrue(gate.tryBeginRefresh())
        gate.finishRefresh(successfully = true)

        assertTrue(gate.isLoaded())
        assertFalse(gate.tryBeginRefresh())
    }

    @Test
    fun overlappingNotificationsDoNotStartParallelHistoryReads() {
        val gate = NotificationHistoryRuleRefreshGate()

        assertTrue(gate.tryBeginRefresh())
        repeat(20) {
            assertFalse(gate.tryBeginRefresh())
        }

        gate.finishRefresh(successfully = false)
        assertTrue(gate.tryBeginRefresh())
        gate.finishRefresh(successfully = true)
    }
}
