package com.thelightphone.sample

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale

internal class MessageTimestampFormatter(locale: Locale, private val clock: Clock) {
    private val time = DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT).withLocale(locale)
    private val dateTime = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT).withLocale(locale)

    fun format(timestampMillis: Long): String? {
        if (timestampMillis == 0L) return null
        val sentAt = Instant.ofEpochMilli(timestampMillis).atZone(clock.zone)
        val formatter = if (sentAt.toLocalDate() == LocalDate.now(clock)) time else dateTime
        return formatter.format(sentAt)
    }
}
