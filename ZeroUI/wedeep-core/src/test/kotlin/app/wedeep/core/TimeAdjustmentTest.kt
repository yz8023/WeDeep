package app.wedeep.core

import app.wedeep.core.model.TimeAdjustment
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import org.junit.Assert.*
import org.junit.Test

class TimeAdjustmentTest {
    private fun date(y:Int,m:Int,d:Int,h:Int=12,zone:String="Asia/Shanghai"): Long =
        GregorianCalendar(TimeZone.getTimeZone(zone)).apply { clear(); set(y,m-1,d,h,0,0) }.timeInMillis
    @Test fun calendarClampsLeapDayAndMonthEnd() {
        assertEquals(date(2023,2,28),TimeAdjustment(years=-1).apply(date(2024,2,29),"Asia/Shanghai"))
        assertEquals(date(2024,2,29),TimeAdjustment(months=1).apply(date(2024,1,31),"Asia/Shanghai"))
        assertEquals(date(2006,12,13),TimeAdjustment(years=-20).apply(date(2026,12,13),"Asia/Shanghai"))
    }
    @Test fun calendarDayDiffersFromElapsedHoursAtDst() {
        val base=date(2024,3,9,12,"America/New_York")
        assertEquals(23*3600000L,TimeAdjustment(days=1).apply(base,"America/New_York")-base)
        assertEquals(24*3600000L,TimeAdjustment(hours=24).apply(base,"America/New_York")-base)
    }
    @Test fun combinesNegativeOffsetsAndAbsolute() {
        val base=date(2026,12,13)
        assertEquals(base-3*86400000L-2*3600000L-3*60000L,TimeAdjustment(days=-3,hours=-2,minutes=-3).apply(base,"Asia/Shanghai"))
        assertEquals(0L,TimeAdjustment(absoluteMs=0).apply(base,"UTC"))
    }
    @Test fun rejectsOverflowAndInvalidZone() {
        assertTrue(runCatching { TimeAdjustment(hours=Long.MAX_VALUE).apply(0,"UTC") }.isFailure)
        assertTrue(runCatching { TimeAdjustment(years=-9998).apply(date(2026,1,1),"UTC") }.isFailure)
        assertTrue(runCatching { TimeAdjustment().apply(0,"missing-zone") }.isFailure)
    }
}
