package com.thexcoder.orderflow.core

enum class OrderStatus { IN_PROGRESS, CLOSED, INTERRUPTED, UNAVAILABLE }

internal data class OrderHistorySummary(
    val status: OrderStatus,
    val latestActivity: ActivityEvent?,
    val lastEmployee: String?
)

private val activityOrder = compareBy<ActivityEvent> { it.timestampUtc }
    .thenBy {
        when (it.eventType) {
            EventType.ORDER_SESSION_CLOSED.name, EventType.ORDER_SESSION_CANCELLED.name -> 2
            EventType.NOTE_ADDED.name, EventType.PHOTO_ADDED.name -> 1
            else -> 0
        }
    }
    .thenBy { it.eventId }

internal fun summarizeOrderHistory(events: List<ActivityEvent>): OrderHistorySummary {
    val latest = events.maxWithOrNull(activityOrder)
    val employee = events.asSequence().filter { it.username != null }.maxWithOrNull(activityOrder)?.username
    val starts = events.filter { it.eventType == EventType.ORDER_CREATED.name || it.eventType == EventType.ORDER_OPENED.name }
    val newestStart = starts.maxOfOrNull { it.timestampUtc }
        ?: return OrderHistorySummary(OrderStatus.UNAVAILABLE, latest, employee)

    val sessions = events.groupBy { it.workingSessionKey }
    val knownKeys = starts.mapNotNullTo(mutableSetOf()) { it.workingSessionKey }
    val statuses = starts.asSequence()
        .filter { it.timestampUtc == newestStart }
        .map { start ->
            val key = start.workingSessionKey
            if (key == null) OrderStatus.UNAVAILABLE
            else workingSessionStatus(sessions.getValue(key), newestStart)
        }.toSet()

    // A close on another phone or session cannot close a known open session.
    // An unmatched event near the latest start can indicate that part of the history is still missing.
    val status = when {
        OrderStatus.IN_PROGRESS in statuses -> OrderStatus.IN_PROGRESS
        events.any { it.timestampUtc >= newestStart && it.workingSessionKey !in knownKeys } -> OrderStatus.UNAVAILABLE
        else -> statuses.singleOrNull() ?: OrderStatus.UNAVAILABLE
    }
    return OrderHistorySummary(status, latest, employee)
}

private val ActivityEvent.workingSessionKey: Pair<String, String>?
    get() = orderSessionId?.let { deviceId to it }

private fun workingSessionStatus(events: List<ActivityEvent>, startedAt: Long): OrderStatus {
    val endings = events.filter {
        it.eventType == EventType.ORDER_SESSION_CLOSED.name || it.eventType == EventType.ORDER_SESSION_CANCELLED.name
    }
    val lastEnding = endings.maxOfOrNull { it.timestampUtc } ?: return OrderStatus.IN_PROGRESS
    val endingType = endings.map { it.eventType }.distinct().singleOrNull()
    // Clock rollback can invalidate a login and record a cancellation before its original start time.
    if (lastEnding < startedAt) {
        return if (endingType == EventType.ORDER_SESSION_CANCELLED.name) OrderStatus.INTERRUPTED else OrderStatus.UNAVAILABLE
    }
    if (events.any { it.timestampUtc > lastEnding }) return OrderStatus.UNAVAILABLE
    return when (endingType) {
        EventType.ORDER_SESSION_CLOSED.name -> OrderStatus.CLOSED
        EventType.ORDER_SESSION_CANCELLED.name -> OrderStatus.INTERRUPTED
        else -> OrderStatus.UNAVAILABLE
    }
}
