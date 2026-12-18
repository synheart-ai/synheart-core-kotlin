package ai.synheart.core

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

/** `wake_calendar_date` is the local wake date as days since 1970-01-01. */
class LocalEpochDayTest {

    private fun ms(local: LocalDateTime, zone: ZoneId): Long =
        local.atZone(zone).toInstant().toEpochMilli()

    @Test
    fun `is the local date as days since 1970-01-01`() {
        val utc = ZoneId.of("UTC")
        assertEquals(0, Synheart.localEpochDay(ms(LocalDateTime.of(1970, 1, 1, 12, 0), utc), utc))
        assertEquals(
            20794,
            Synheart.localEpochDay(ms(LocalDateTime.of(2026, 12, 7, 12, 0), utc), utc),
        )
    }

    @Test
    fun `every local time of one day maps to that day, far from UTC`() {
        for (zone in listOf("Pacific/Kiritimati", "Pacific/Pago_Pago", "Asia/Kolkata")) {
            val z = ZoneId.of(zone)
            val day = LocalDate.of(2026, 12, 7).toEpochDay().toInt()
            assertEquals(zone, day, Synheart.localEpochDay(ms(LocalDateTime.of(2026, 12, 7, 0, 0), z), z))
            assertEquals(zone, day, Synheart.localEpochDay(ms(LocalDateTime.of(2026, 12, 7, 7, 0), z), z))
            assertEquals(zone, day, Synheart.localEpochDay(ms(LocalDateTime.of(2026, 12, 7, 23, 59), z), z))
            assertEquals(zone, day + 1, Synheart.localEpochDay(ms(LocalDateTime.of(2026, 12, 8, 0, 0), z), z))
        }
    }

    @Test
    fun `a morning wake at UTC+14 is not the UTC day`() {
        // 07:00 on 7 Dec at UTC+14 is 17:00 on 6 Dec in UTC.
        val z = ZoneId.of("Pacific/Kiritimati")
        val wake = ms(LocalDateTime.of(2026, 12, 7, 7, 0), z)
        assertEquals(20794, Synheart.localEpochDay(wake, z))
        assertEquals(20793, Synheart.epochDayFor(wake))
    }
}
