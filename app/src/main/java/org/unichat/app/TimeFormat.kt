package org.unichat.app

import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object TimeFormat {
    private var use24h: Boolean? = null
    private var locale: Locale = Locale.getDefault()
    private var zoneId: String = TimeZone.getDefault().id
    private var timeFmt = localised("hm", locale)
    private var dayFmt = SimpleDateFormat("EEE", locale)
    private var dateFmt = localised("ddMMyyyy", locale)

    private fun localised(skeleton: String, loc: Locale) = SimpleDateFormat(
        android.text.format.DateFormat.getBestDateTimePattern(loc, skeleton), loc
    )

    fun refreshClockFormat(context: Context) {
        val h24 = android.text.format.DateFormat.is24HourFormat(context)
        val loc = Locale.getDefault()
        val zone = TimeZone.getDefault().id
        if (use24h == h24 && locale == loc && zoneId == zone) return
        use24h = h24
        if (locale != loc || zoneId != zone) {
            locale = loc
            zoneId = zone
            dayFmt = SimpleDateFormat("EEE", loc)
            dateFmt = localised("ddMMyyyy", loc)
            sepFmt = localised("MMMMd", loc)
            sepYearFmt = localised("MMMMdyyyy", loc)
            calA = Calendar.getInstance()
            calB = Calendar.getInstance()
        }
        timeFmt = localised(if (h24) "Hm" else "hm", loc)
    }

    private var calA = Calendar.getInstance()
    private var calB = Calendar.getInstance()

    private fun atSeconds(cal: Calendar, epochSeconds: Long): Calendar {
        cal.timeInMillis = epochSeconds * 1000
        return cal
    }

    private fun now(): Calendar = atSeconds(calB, System.currentTimeMillis() / 1000)

    fun clock(epochSeconds: Long): String = timeFmt.format(Date(epochSeconds * 1000))

    fun mmss(seconds: Int): String {
        val s = seconds.coerceAtLeast(0)
        return "%d:%02d".format(s / 60, s % 60)
    }

    fun duration(seconds: Int): String =
        if (seconds < 3600) mmss(seconds)
        else "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)

    private val TTL_UNITS = listOf(
        31536000 to MeasureUnit.YEAR,
        2678400 to MeasureUnit.MONTH,
        604800 to MeasureUnit.WEEK,
        86400 to MeasureUnit.DAY,
        3600 to MeasureUnit.HOUR,
        60 to MeasureUnit.MINUTE,
    )

    fun ttl(context: Context, seconds: Int): String {
        val (size, unit) = TTL_UNITS.firstOrNull { (size, _) -> seconds >= size && seconds % size == 0 }
            ?: (1 to MeasureUnit.SECOND)
        return MeasureFormat.getInstance(context.resources.configuration.locales[0], MeasureFormat.FormatWidth.WIDE)
            .format(Measure(seconds / size, unit))
    }

    fun parseSeconds(text: String): Int {
        val parts = text.split(":")
        if (parts.size != 2) return 0
        val m = parts[0].toIntOrNull() ?: return 0
        val s = parts[1].toIntOrNull() ?: return 0
        return m * 60 + s
    }

    fun compact(context: Context, epochSeconds: Long): String {
        if (epochSeconds <= 0) return ""
        val then = atSeconds(calA, epochSeconds)
        val days = daysBetween(then, now())
        return when (days) {
            0 -> clock(epochSeconds)
            1 -> context.getString(R.string.yesterday)
            in 2..6 -> dayFmt.format(then.time)
            else -> dateFmt.format(then.time)
        }
    }

    fun compactWithTime(context: Context, epochSeconds: Long): String {
        if (epochSeconds <= 0) return ""
        val time = clock(epochSeconds)
        val then = atSeconds(calA, epochSeconds)
        val days = daysBetween(then, now())
        val day = when (days) {
            0 -> context.getString(R.string.today_lc)
            1 -> context.getString(R.string.yesterday_lc)
            in 2..6 -> dayFmt.format(then.time)
            else -> dateFmt.format(then.time)
        }
        return context.getString(R.string.day_at_time, day, time)
    }

    private var sepFmt = localised("MMMMd", locale)
    private var sepYearFmt = localised("MMMMdyyyy", locale)

    fun dateSeparator(context: Context, epochSeconds: Long): String {
        if (epochSeconds <= 0) return ""
        val then = atSeconds(calA, epochSeconds)
        val now = now()
        return when (daysBetween(then, now)) {
            0 -> context.getString(R.string.today)
            1 -> context.getString(R.string.yesterday)
            else -> {
                val fmt = if (then.get(Calendar.YEAR) == now.get(Calendar.YEAR)) sepFmt else sepYearFmt
                fmt.format(then.time)
            }
        }
    }

    fun sameDay(a: Long, b: Long): Boolean {
        if (a <= 0 || b <= 0) return a == b
        return dayStampOf(atSeconds(calA, a)) == dayStampOf(atSeconds(calB, b))
    }

    fun dayStamp(): Int = dayStampOf(now())

    private fun dayStampOf(c: Calendar): Int =
        c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR)

    private fun daysBetween(from: Calendar, to: Calendar): Int =
        (julianDay(to) - julianDay(from)).toInt()

    private fun julianDay(c: Calendar): Long {
        val y = c.get(Calendar.YEAR).toLong()
        val m = (c.get(Calendar.MONTH) + 1).toLong()
        val d = c.get(Calendar.DAY_OF_MONTH).toLong()
        val a = (14 - m) / 12
        val yy = y + 4800 - a
        val mm = m + 12 * a - 3
        return d + (153 * mm + 2) / 5 + 365 * yy + yy / 4 - yy / 100 + yy / 400 - 32045
    }
}
