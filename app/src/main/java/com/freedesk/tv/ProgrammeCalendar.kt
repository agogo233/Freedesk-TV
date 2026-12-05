package com.freedesk.tv

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal fun programmeTime(time: Long, zone: ZoneId = ZoneId.systemDefault(), showOffset: Boolean = false) =
    DateTimeFormatter.ofPattern("MM-dd HH:mm" + if (showOffset) " XXX" else "").withZone(zone).format(Instant.ofEpochMilli(time))

internal data class ProgrammeCalendar(val days: List<LocalDate>, val day: LocalDate?, val rows: List<Programme>)

internal fun nearestProgrammeDate(days: Collection<LocalDate>, requested: LocalDate) =
    days.minByOrNull { kotlin.math.abs(it.toEpochDay() - requested.toEpochDay()) }

/** Programmes belong to their start date; an overnight current programme keeps that date selected. */
internal class ProgrammeCalendarIndex(private val schedule: List<Programme>, private val zone: ZoneId) {
    private val grouped = schedule.groupBy { date(it.start) }.toSortedMap()
    private val days = grouped.keys.toList()

    fun matches(schedule: List<Programme>, zone: ZoneId) = this.schedule === schedule && this.zone == zone

    fun calendar(now: Long, requested: LocalDate?): ProgrammeCalendar {
        val today = date(now)
        val day = requested?.let { if (it in grouped) it else nearestProgrammeDate(days, it) }
            ?: schedule.firstOrNull { it.current(now) }?.let { date(it.start) }
            ?: today.takeIf { it in grouped } ?: days.firstOrNull { it > today } ?: days.lastOrNull()
        return ProgrammeCalendar(days, day, day?.let { grouped[it] }.orEmpty())
    }

    private fun date(time: Long) = Instant.ofEpochMilli(time).atZone(zone).toLocalDate()
}

internal fun programmeFocusIndex(rows: List<Programme>, anchor: Programme?, now: Long): Int {
    if (rows.isEmpty()) return 0
    if (anchor != null) {
        val identity = rows.indexOfFirst { it.channel == anchor.channel && it.start == anchor.start && it.title == anchor.title }
        if (identity >= 0) return identity
        return rows.indices.minBy { kotlin.math.abs(rows[it].start - anchor.start) }
    }
    return rows.indexOfFirst { it.current(now) }.coerceAtLeast(0)
}
