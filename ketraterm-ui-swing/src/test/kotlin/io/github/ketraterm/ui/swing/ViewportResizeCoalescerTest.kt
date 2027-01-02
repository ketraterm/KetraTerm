/*
 * Copyright 2026 Gagik Sargsyan
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ketraterm.ui.swing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ViewportResizeCoalescerTest {
    private class FakeClock(var now: Long = 0L) : ViewportResizeClock {
        override fun nowMillis(): Long = now
    }

    private class FakeScheduler(
        private val clock: FakeClock,
    ) : ViewportResizeScheduler {
        class Event(val due: Long, val action: Runnable) {
            var cancelled: Boolean = false
        }

        val events = mutableListOf<Event>()

        override fun schedule(
            delayMillis: Long,
            action: Runnable,
        ): ViewportResizeScheduledHandle {
            val event = Event(clock.now + delayMillis, action)
            events += event
            return ViewportResizeScheduledHandle { event.cancelled = true }
        }

        fun liveEvents(): List<Event> = events.filter { !it.cancelled }

        fun nextDue(): Long? = liveEvents().minOfOrNull { it.due }

        fun fireNext() {
            val event = liveEvents().minByOrNull { it.due } ?: return
            assertTrue(event.due <= clock.now, "event is not due yet: ${event.due} > ${clock.now}")
            event.cancelled = true
            event.action.run()
        }
    }

    private val clock = FakeClock()
    private val scheduler = FakeScheduler(clock)
    private val binding1 = Any()
    private val binding2 = Any()
    private val deadlines = mutableListOf<Triple<ViewportResizeDeadlineKind, ViewportResizeTarget?, Long>>()

    private fun coalescer() =
        ViewportResizeCoalescer(
            clock = clock,
            scheduler = scheduler,
            onDeadline = { kind, target, generation -> deadlines += Triple(kind, target, generation) },
        ).also { it.bind(binding1) }

    private fun target(
        columns: Int,
        rows: Int,
        binding: Any = binding1,
        revision: Long = 1L,
        pixelWidth: Int = columns * 8,
        pixelHeight: Int = rows * 16,
    ) = ViewportResizeTarget(binding, revision, columns, rows, pixelWidth, pixelHeight)

    @Test
    fun `quiet and max deadlines coalesce while identical targets do not refresh`() {
        val coalescer = coalescer()
        val a = target(10, 2)
        coalescer.observeAutomatic(a)
        assertEquals(180L, scheduler.nextDue())
        clock.now = 100L
        // Identical target must not refresh the quiet deadline.
        coalescer.observeAutomatic(a)
        assertEquals(180L, scheduler.nextDue())
        clock.now = 100L
        coalescer.observeAutomatic(target(12, 2))
        assertEquals(280L, scheduler.nextDue(), "quiet = last change + 180")
        // Continuous changes hit the fixed first-change max of 500.
        clock.now = 300L
        coalescer.observeAutomatic(target(14, 2))
        clock.now = 450L
        coalescer.observeAutomatic(target(16, 2))
        assertEquals(500L, scheduler.nextDue(), "max deadline is anchored at the first change")
        clock.now = 500L
        scheduler.fireNext()
        assertEquals(ViewportResizeDeadlineKind.AUTOMATIC, deadlines.single().first)
        assertEquals(16, deadlines.single().second?.columns)
        val pending = coalescer.pendingObservation
        assertTrue(pending != null && pending.dueDispatched)
        // A dispatched deadline is not rescheduled for the same target.
        assertNull(scheduler.nextDue())
        coalescer.observeAutomatic(target(18, 2))
        assertEquals(680L, scheduler.nextDue(), "a new target starts a fresh quiet window")
    }

    @Test
    fun `sub-grid pixel changes with identical metadata keep the target and deadline`() {
        val coalescer = coalescer()
        val same = target(10, 2)
        coalescer.observeAutomatic(same)
        clock.now = 50L
        coalescer.observeAutomatic(target(10, 2))
        assertEquals(same, coalescer.pendingObservation?.target)
        assertEquals(180L, scheduler.nextDue())
    }

    @Test
    fun `zero size or hidden state clears pending and stops timers`() {
        val coalescer = coalescer()
        coalescer.observeAutomatic(target(10, 2))
        assertTrue(scheduler.liveEvents().isNotEmpty())
        coalescer.observeAutomatic(null)
        assertNull(coalescer.pendingObservation)
        assertNull(coalescer.desiredTarget())
        assertTrue(scheduler.liveEvents().isEmpty())
        coalescer.observeAutomatic(target(12, 3))
        coalescer.detach()
        assertNull(coalescer.pendingObservation)
        assertNull(coalescer.desiredTarget())
        assertTrue(scheduler.liveEvents().isEmpty())
    }

    @Test
    fun `stale timer identity after detach and rebind does not drive the coalescer`() {
        val coalescer = coalescer()
        val first = target(10, 2)
        coalescer.observeAutomatic(first)
        val stale = scheduler.events.single()
        coalescer.detach()
        coalescer.attach(binding1, target(12, 2), acknowledgeActualGrid = false)
        clock.now = 500L
        stale.action.run() // old generation
        assertTrue(deadlines.isEmpty(), "stale scheduling identity must be ignored")
        assertNull(coalescer.pendingObservation)
    }

    @Test
    fun `retry timer is independent and deliverable once`() {
        val coalescer = coalescer()
        assertTrue(coalescer.scheduleRetry(target(10, 2), 500L))
        assertEquals(500L, scheduler.nextDue())
        clock.now = 499L
        assertNull(deadlines.firstOrNull())
        clock.now = 500L
        scheduler.fireNext()
        assertEquals(ViewportResizeDeadlineKind.RETRY, deadlines.single().first)
        assertNull(coalescer.retryScheduledAt)
        assertTrue(scheduler.liveEvents().isEmpty())
    }

    @Test
    fun `outstanding tokens are ordered and only final non-transferred installs advance lastInstalled`() {
        val coalescer = coalescer()
        val target1 = target(10, 2)
        val token1 = coalescer.createToken(ViewportResizeRequestKind.AUTOMATIC, binding1, 1L, target1) {}
        coalescer.registerAccepted(token1)
        assertTrue(coalescer.hasAutomaticOutstandingForCurrentBinding())
        assertEquals(token1, coalescer.lastOutstandingForCurrentBinding())
        // Older token cannot overwrite newer installed state.
        coalescer.advanceLastInstalled(token1, target1, binding1, true, 1L)
        assertEquals(target1, coalescer.lastInstalledTarget())
        val target2 = target(12, 3)
        val token2 = coalescer.createToken(ViewportResizeRequestKind.EXPLICIT, binding1, 1L, target2) {}
        coalescer.registerAccepted(token2)
        assertFalse(token1.sequence >= token2.sequence)
        coalescer.advanceLastInstalled(token1, target(14, 4), binding1, true, 1L)
        assertEquals(target1, coalescer.lastInstalledTarget(), "older submission cannot regress lastInstalled")
        coalescer.advanceLastInstalled(token2, target2, binding1, true, 1L)
        assertEquals(target2, coalescer.lastInstalledTarget())
        // Settings or binding mismatch is rejected.
        coalescer.advanceLastInstalled(token2, target(16, 5), binding1, true, 2L)
        assertEquals(target2, coalescer.lastInstalledTarget())
        coalescer.settleToken(token1)
        coalescer.settleToken(token2)
        assertTrue(coalescer.outstandingTokens().isEmpty())
    }

    @Test
    fun `binding identity isolates outstanding automatic coverage and lifecycle`() {
        val coalescer = coalescer()
        val token1 = coalescer.createToken(ViewportResizeRequestKind.AUTOMATIC, binding1, 1L, target(10, 2)) {}
        coalescer.registerAccepted(token1)
        assertTrue(coalescer.hasAutomaticOutstandingForCurrentBinding())
        coalescer.unbind()
        assertFalse(coalescer.hasAutomaticOutstandingForCurrentBinding())
        assertNull(coalescer.currentBinding)
        coalescer.bind(binding2)
        val token2 = coalescer.createToken(ViewportResizeRequestKind.AUTOMATIC, binding2, 1L, target(10, 2, binding2)) {}
        coalescer.registerAccepted(token2)
        assertTrue(coalescer.hasAutomaticOutstandingForCurrentBinding())
        coalescer.settleToken(token1)
        assertTrue(coalescer.outstandingTokens().none { it === token1 })
        assertTrue(coalescer.outstandingTokens().any { it === token2 })
        // Old token settlement only removes itself and cannot advance the new binding.
        coalescer.advanceLastInstalled(token1, target(10, 2), binding2, true, 1L)
        assertNull(coalescer.lastInstalledTarget())
    }
}
