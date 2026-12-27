package app.wedeep.core.model

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** Calendar units are applied first in the selected zone; clock units are elapsed durations. */
data class TimeAdjustment(
    val years: Int = 0,val months: Int = 0,val days: Int = 0,
    val hours: Long = 0,val minutes: Long = 0,val seconds: Long = 0,
    val absoluteMs: Long? = null,
) {
    fun apply(originalMs: Long,zoneId: String): Long {
        require(zoneId in TimeZone.getAvailableIDs().toSet()) { "Unknown time zone" }
        val result = if(absoluteMs != null) absoluteMs else {
            require(years in -9998..9998 && months in -119976..119976 && days in -3652058..3652058) { "Calendar offset out of range" }
            val calendar = GregorianCalendar(TimeZone.getTimeZone(zoneId)).apply {
                timeInMillis = originalMs
                add(Calendar.YEAR,years)
                add(Calendar.MONTH,months)
                add(Calendar.DAY_OF_MONTH,days)
            }
            val duration = Math.addExact(Math.addExact(Math.multiplyExact(hours,3600000),Math.multiplyExact(minutes,60000)),Math.multiplyExact(seconds,1000))
            Math.addExact(calendar.timeInMillis,duration)
        }
        val checked = GregorianCalendar(TimeZone.getTimeZone(zoneId)).apply { timeInMillis = result }
        require(checked.get(Calendar.ERA) == GregorianCalendar.AD && checked.get(Calendar.YEAR) in 1..9999) { "Result outside years 1..9999" }
        return result
    }
}
