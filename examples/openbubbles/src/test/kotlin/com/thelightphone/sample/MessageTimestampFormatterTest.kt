package com.thelightphone.sample

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class MessageTimestampFormatterTest {
    private val clock = Clock.fixed(Instant.parse("2026-12-06T08:30:00Z"), ZoneId.of("America/Los_Angeles"))

    @Test
    fun missingTimestampIsOmitted() {
        assertNull(MessageTimestampFormatter(Locale.UK, clock).format(0L))
    }

    @Test
    fun messagesOnTheSameLocalDateShowOnlyTheTimeInTheSelectedLocale() {
        val sentAt = Instant.parse("2026-12-06T08:10:00Z").toEpochMilli()
        assertEquals("00:10", MessageTimestampFormatter(Locale.UK, clock).format(sentAt))
        assertEquals("12:10 AM", MessageTimestampFormatter(Locale.US, clock).format(sentAt)?.replace('\u202f', ' '))
    }

    @Test
    fun messagesBeforeLocalMidnightShowTheDateEvenOnTheSameUtcDate() {
        val sentAt = Instant.parse("2026-12-06T07:50:00Z")
        val expected = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(Locale.UK)
            .format(sentAt.atZone(clock.zone))
        assertEquals(expected, MessageTimestampFormatter(Locale.UK, clock).format(sentAt.toEpochMilli()))
    }
}
