package com.thexcoder.orderflow

import com.thexcoder.orderflow.core.ActivityEvent
import com.thexcoder.orderflow.core.EventType
import com.thexcoder.orderflow.core.OrderStatus
import com.thexcoder.orderflow.core.summarizeOrderHistory
import org.junit.Assert.assertEquals
import org.junit.Test

class OrderHistoryTest {
    @Test fun createCloseAndReopenEvenWhenEventsShareATimestamp() {
        val created = event(EventType.ORDER_CREATED, "a", 1)
        val closed = event(EventType.ORDER_SESSION_CLOSED, "a", 1)
        val opened = event(EventType.ORDER_OPENED, "b", 1, username = "Bea")

        assertEquals(OrderStatus.IN_PROGRESS, summarizeOrderHistory(listOf(created)).status)
        val finished = summarizeOrderHistory(listOf(closed, created))
        assertEquals(OrderStatus.CLOSED, finished.status)
        assertEquals(closed, finished.latestActivity)
        assertEquals(OrderStatus.IN_PROGRESS, summarizeOrderHistory(listOf(opened, closed, created)).status)
    }

    @Test fun delayedCloseFromAnOlderSessionCannotCloseTheCurrentSession() {
        val first = event(EventType.ORDER_CREATED, "first", 1)
        val oldClose = event(EventType.ORDER_SESSION_CLOSED, "first", 4)
        val reopen = event(EventType.ORDER_OPENED, "second", 3, "phone-b", "Bea")
        val note = event(EventType.NOTE_ADDED, "second", 5, "phone-b", "Bea")
        val history = listOf(note, oldClose, reopen, first, oldClose)

        val summary = summarizeOrderHistory(history)
        assertEquals(OrderStatus.IN_PROGRESS, summary.status)
        assertEquals("Bea", summary.lastEmployee)
        assertEquals(note, summary.latestActivity)
        assertEquals(summary, summarizeOrderHistory(history.reversed()))
    }

    @Test fun sessionIdsAreScopedToTheDeviceThatOpenedThem() {
        val opened = event(EventType.ORDER_OPENED, "same-id", 1)
        val remoteClose = event(EventType.ORDER_SESSION_CLOSED, "same-id", 2, "phone-b")
        assertEquals(OrderStatus.IN_PROGRESS, summarizeOrderHistory(listOf(opened, remoteClose)).status)
    }

    @Test fun interruptionIsExplicitAndSurvivesClockRollback() {
        val opened = event(EventType.ORDER_OPENED, "a", 2)
        val interrupted = event(EventType.ORDER_SESSION_CANCELLED, "a", 3)
        assertEquals(OrderStatus.INTERRUPTED, summarizeOrderHistory(listOf(opened, interrupted, interrupted)).status)
        assertEquals(
            OrderStatus.INTERRUPTED,
            summarizeOrderHistory(listOf(opened, interrupted.copy(timestampUtc = 1))).status
        )
    }

    @Test fun missingOrContradictoryEventsCannotEstablishAClosedStatus() {
        val opened = event(EventType.ORDER_OPENED, "a", 1)
        val closed = event(EventType.ORDER_SESSION_CLOSED, "a", 2)
        val cancelled = event(EventType.ORDER_SESSION_CANCELLED, "a", 3)
        val orphan = event(EventType.NOTE_ADDED, "missing-start", 4)
        assertEquals(OrderStatus.UNAVAILABLE, summarizeOrderHistory(emptyList()).status)
        assertEquals(OrderStatus.UNAVAILABLE, summarizeOrderHistory(listOf(closed)).status)
        assertEquals(OrderStatus.UNAVAILABLE, summarizeOrderHistory(listOf(opened, closed, cancelled)).status)
        assertEquals(OrderStatus.UNAVAILABLE, summarizeOrderHistory(listOf(opened, closed, orphan)).status)
        assertEquals(OrderStatus.IN_PROGRESS, summarizeOrderHistory(listOf(opened, closed.copy(orderSessionId = null))).status)
    }

    private fun event(
        type: EventType,
        session: String,
        time: Long,
        device: String = "phone-a",
        username: String = "Alice"
    ) = ActivityEvent(
        eventType = type.name, timestampUtc = time, timezoneId = "UTC", username = username,
        employeeId = username, deviceId = device, deviceModel = "Pixel 4a",
        orderNumber = "ord123", orderSessionId = session
    )
}
