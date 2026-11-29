package com.taotao.music.update

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PatchConfirmationTest {
    @Test
    fun latePatchGetsItsOwnStablePeriod() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 0) { confirmed += it }
        confirmation.confirmAppStable(0)
        advanceTimeBy(10_000)
        confirmation.activated(1)
        runCurrent()
        advanceTimeBy(4_999)
        assertTrue(confirmed.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(1), confirmed)
    }

    @Test
    fun oldStartupConfirmationCannotConfirmNewPatchEarly() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 1) { confirmed += it }
        confirmation.activated(2)
        confirmation.confirmAppStable(1)
        runCurrent()
        assertTrue(confirmed.isEmpty())
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(2), confirmed)
    }

    @Test
    fun replacingPendingPatchRestartsObservation() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 0) { confirmed += it }
        confirmation.confirmAppStable(0)
        confirmation.activated(1)
        runCurrent()
        advanceTimeBy(4_000)
        confirmation.activated(2)
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertTrue(confirmed.isEmpty())
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(listOf(2), confirmed)
    }

    @Test
    fun noConfirmationUntilHostReportsStableStartup() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 0) { confirmed += it }
        confirmation.activated(1)
        advanceTimeBy(30_000)
        runCurrent()
        assertTrue(confirmed.isEmpty())
        confirmation.confirmAppStable(0)
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(1), confirmed)
    }

    @Test
    fun observedStartupPatchCanBeConfirmedImmediately() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 3) { confirmed += it }
        confirmation.confirmAppStable(3)
        assertEquals(listOf(3), confirmed)
    }

    @Test
    fun repeatedRestorationOfSamePatchDoesNotPostponeConfirmation() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 0) { confirmed += it }
        confirmation.confirmAppStable(0)
        confirmation.activated(1)
        runCurrent()
        repeat(4) {
            advanceTimeBy(1_000)
            confirmation.activated(1)
            runCurrent()
        }
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(1), confirmed)
    }

    @Test
    fun restoringPatchAfterIgnoredConfirmationSchedulesAnotherAttempt() = runTest {
        val confirmed = mutableListOf<Int>()
        val confirmation = PatchConfirmation(backgroundScope, 1) { confirmed += it }
        confirmation.confirmAppStable(0)
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        confirmation.activated(1)
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf(1, 1), confirmed)
    }
}
