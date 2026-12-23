package com.health.server

import com.health.api.Appointment
import com.health.api.DeviceInfo
import com.health.api.DeviceKind
import com.health.api.IngestBatch
import com.health.api.LabResult
import com.health.api.LabTarget
import com.health.api.Metric
import com.health.api.Module
import com.health.api.Profile
import com.health.api.ReportSectionKey
import com.health.api.Sample
import com.health.api.SleepSession
import com.health.api.StressDay
import com.health.api.Units
import com.health.server.modules.EntryKind
import com.health.server.platform.ReportDates
import com.health.server.platform.ReportSection
import com.health.server.platform.ReportTable
import com.health.server.platform.Say
import com.health.server.platform.compact
import com.health.server.tracking.StressHooks
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/** What the doctor's report says, with made-up data: weeks from the first data, the previous period, heads-ups, temperature, labs once, highlights. */
class ReportContentTest {
    private val minute = 60_000L
    private val hour = 60 * minute
    private val day = 24 * hour
    private val now = 1_794_470_400_000L // 2026-11-12 08:00 UTC
    private val today = LocalDate.of(2026, 11, 12)
    private val from = today.minusDays(29)
    private val ring = DeviceInfo(DeviceKind.COLMI_RING, "30:36:43:34:C3:01", "COLMI R02_C301")

    private fun at(date: LocalDate, hour: Int, minute: Int = 0) = date.atTime(hour, minute).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun setup(profile: Profile = Profile(timezone = "UTC")): Triple<Services, String, Profile> {
        val s = testServices(clock = { now })
        runBlocking { s.bootstrap() }
        val me = runBlocking { s.users.byUsername("admin")!!.id }
        val withModules = profile.copy(modules = profile.modules + Module.DEFAULT + Module.VITALS + Module.MEDICATIONS + Module.HORMONES + Module.APPOINTMENTS)
        runBlocking { s.profiles.put(me, withModules) }
        return Triple(s, me, withModules)
    }

    private fun sections(s: Services, me: String, profile: Profile, key: ReportSectionKey, from: LocalDate = this.from, to: LocalDate = today): ReportSection? =
        runBlocking { s.platform.reports.sections(me, profile, from, to, listOf(key)) }.firstOrNull()

    private fun ReportSection.table(title: String) = tables.firstOrNull { it.title == title }

    /** A night of sleep and a day of steps for each of the days [days] back from the day before today (no stages: this device doesn't tell them apart). */
    private fun record(s: Services, me: String, days: IntRange, steps: Boolean = true, sleep: Boolean = true) {
        for (back in days) {
            val d = today.minusDays(back.toLong())
            val bed = at(d.minusDays(1), 23, back % 4 * 10)
            runBlocking {
                s.ingest.ingest(
                    me,
                    IngestBatch(
                        ring,
                        samples = listOf(
                            Sample(Metric.RESTING_HEART_RATE, at(d, 12), value = 56.0 + back % 5),
                            Sample(Metric.HRV, at(d, 12), value = 45.0 + back % 9),
                        ) + (if (steps) listOf(Sample(Metric.STEPS, at(d, 12), at(d, 13), 6000.0 + back * 997 % 5000)) else emptyList()),
                        sleep = if (sleep) listOf(SleepSession(bed, bed + (6.5 + back % 5 * 0.4).times(hour).toLong())) else emptyList(),
                    ),
                )
            }
        }
    }

    @Test
    fun `weekly tables start at the first week with data, and the summary says when it began`() {
        val (s, me, profile) = setup()
        // Only the last twelve days have anything: the period is thirty.
        record(s, me, 1..12)
        val sleep = sections(s, me, profile, ReportSectionKey.SLEEP)!!
        val weeks = sleep.table("By week")!!
        val firstDay = today.minusDays(12)
        val monday = firstDay.with(java.time.DayOfWeek.MONDAY)
        assertEquals(Say.shortDate(monday), weeks.rows.first().first())
        assertTrue(weeks.rows.none { r -> r.drop(1).all { it == "–" } })
        assertTrue(sleep.summary.joinToString(" "), sleep.summary.any { it == "Recorded from ${Say.date(firstDay)}." })

        val activity = sections(s, me, profile, ReportSectionKey.ACTIVITY)!!
        assertEquals(Say.shortDate(monday), activity.table("By week")!!.rows.first().first())
        assertTrue(activity.summary.any { it == "Recorded from ${Say.date(firstDay)}." })
        // The overview says the same.
        assertTrue(sections(s, me, profile, ReportSectionKey.OVERVIEW)!!.summary.any { it.startsWith("Recorded from ") })
    }

    @Test
    fun `nothing is said about when recording began if it was there from the start`() {
        val (s, me, profile) = setup()
        record(s, me, 1..29)
        val sleep = sections(s, me, profile, ReportSectionKey.SLEEP)!!
        assertTrue(sleep.summary.none { it.startsWith("Recorded from") })
    }

    @Test
    fun `falling asleep is only mentioned where the device measured it`() {
        val (s, me, profile) = setup()
        record(s, me, 1..10)
        val sleep = sections(s, me, profile, ReportSectionKey.SLEEP)!!
        assertTrue(sleep.summary.joinToString(" "), sleep.summary.none { it.contains("Falling asleep") })
    }

    @Test
    fun `a column with nothing in it is dropped, and the first one stays`() {
        val t = ReportTable("T", listOf("Day", "A", "B", "C"), listOf(listOf("1", "x", "", "–"), listOf("2", "y", " ", "-"))).compact()
        assertEquals(listOf("Day", "A"), t.header)
        assertEquals(listOf(listOf("1", "x"), listOf("2", "y")), t.rows)
        val same = ReportTable("T", listOf("Day", "A"), listOf(listOf("1", "x")))
        assertTrue(same.compact() === same)
        // The first column stays even if it's empty (a label column).
        assertEquals(listOf("", "A"), ReportTable("T", listOf("", "A"), listOf(listOf("", "x"))).compact().header)
    }

    @Test
    fun `dates in a period that crosses a year carry the year, and ones in a single year don't`() {
        val zone = ZoneOffset.UTC
        val within = ReportDates(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), zone)
        assertEquals("10 Oct", within.day("2026-10-10"))
        assertEquals("10 Oct 2026", within.full("2026-10-10"))
        val across = ReportDates(LocalDate.of(2026, 12, 1), LocalDate.of(2027, 1, 31), zone)
        assertEquals("10 Dec 2026", across.day("2026-12-10"))
        assertEquals("3 Jan 2027", across.day(LocalDate.of(2027, 1, 3)))
        assertEquals("", across.day(null as String?))
    }

    @Test
    fun `the averages are set against the days before, and the columns go when there are none`() {
        val (s, me, profile) = setup()
        // Sixty days: the thirty before the period are on average lower in steps.
        record(s, me, 1..59)
        val overview = sections(s, me, profile, ReportSectionKey.OVERVIEW)!!
        val averages = overview.table("Averages")!!
        assertTrue(averages.header.toString(), averages.header.contains("Previous 30 days"))
        assertTrue(averages.header.contains("Change"))
        val row = averages.rows.first { it.first() == "Steps" }
        assertNotEquals("–", row[averages.header.indexOf("Previous 30 days")])
        val change = row[averages.header.indexOf("Change")]
        assertTrue(change, change == "no change" || change.startsWith("+") || change.startsWith("-"))

        // With nothing before the period, those two columns aren't shown.
        val (s2, me2, profile2) = setup()
        record(s2, me2, 1..29)
        val alone = sections(s2, me2, profile2, ReportSectionKey.OVERVIEW)!!.table("Averages")!!
        assertFalse(alone.header.toString(), alone.header.any { it.startsWith("Previous") || it == "Change" })
    }

    @Test
    fun `heads-ups in the period are listed with their level, with a caption, and counted in the highlights`() {
        val (s, me, profile) = setup()
        val spell = now - 2 * hour
        runBlocking {
            s.ingest.ingest(
                me,
                IngestBatch(ring, samples = (0..8).map { Sample(Metric.HEART_RATE, spell + it * 5 * minute, value = 128.0) } + Sample(Metric.STEPS, spell - hour, spell + hour, 40.0)),
            )
            s.alerts.check(me, force = true)
        }
        val overview = sections(s, me, profile, ReportSectionKey.OVERVIEW)!!
        val alerts = overview.table("Alerts in this period")!!
        assertEquals(listOf("Date", "What the app noticed", "Level"), alerts.header)
        val row = alerts.rows.single()
        assertEquals("Your heart rate stayed high at rest", row[1])
        assertEquals("Worth telling a doctor", row[2])
        assertTrue(overview.summary.joinToString(" "), overview.summary.any { it.contains("not diagnoses") })
        assertTrue(overview.highlights.joinToString(" "), overview.highlights.any { it.startsWith("1 heads-up from the app") })

        // None in a quiet period: no table, no caption.
        val (s2, me2, profile2) = setup()
        record(s2, me2, 1..10)
        val quiet = sections(s2, me2, profile2, ReportSectionKey.OVERVIEW)!!
        assertNull(quiet.table("Alerts in this period"))
        assertTrue(quiet.summary.none { it.contains("not diagnoses") })
    }

    @Test
    fun `temperature is in Vitals in the person's own units, with fevers as spells and the ring's skin as a difference`() {
        for (units in listOf(Units.METRIC, Units.IMPERIAL)) {
            val (s, me, profile) = setup(Profile(timezone = "UTC", units = units))
            for ((back, v) in listOf(10 to 36.6, 5 to 38.2, 4 to 38.6, 1 to 36.8)) {
                runBlocking { s.ingest.manualSample(me, Sample(Metric.BODY_TEMPERATURE, at(today.minusDays(back.toLong()), 9), value = v)) }
            }
            val vitals = sections(s, me, profile, ReportSectionKey.VITALS)!!
            val unit = if (units == Units.IMPERIAL) "°F" else "°C"
            val table = vitals.table("Thermometer readings")!!
            assertEquals(4, table.rows.size)
            assertEquals("Typed in", table.rows.first()[2])
            val text = vitals.summary.joinToString(" ")
            assertTrue(text, text.contains(unit))
            assertTrue(text, text.contains("Fever") && text.contains("1 spell"))
            assertTrue(vitals.highlights.joinToString(" "), vitals.highlights.any { it.contains("Thermometer reached") && it.contains(unit) })
            assertEquals(unit == "°F", text.contains("101.5 °F"))
            assertEquals(unit == "°C", text.contains("38.6 °C"))
            assertTrue(vitals.charts.any { it.title == "Thermometer readings" })
        }
    }

    @Test
    fun `a ring's skin temperature is never presented as a body temperature`() {
        val (s, me, profile) = setup()
        for (back in 1..14) {
            val d = today.minusDays(back.toLong())
            val skin = 33.0 + if (back == 2) 1.0 else 0.0
            val times = (0 until 12).map { Sample(Metric.SKIN_TEMPERATURE, at(d, 4) - it * 30 * minute, value = skin) }
            runBlocking { s.ingest.ingest(me, IngestBatch(ring, samples = times)) }
        }
        val vitals = sections(s, me, profile, ReportSectionKey.VITALS) ?: return // no usual yet: nothing to say is the right answer
        val text = vitals.summary.joinToString(" ")
        if (text.contains("skin temperature")) {
            assertTrue(text, text.contains("isn't a body temperature"))
            assertTrue(vitals.charts.any { it.title.contains("against the person's usual") })
        }
        assertTrue(vitals.tables.none { it.title == "Thermometer readings" })
    }

    @Test
    fun `labs appear once, with their range, a flag and what came before, in the section they belong to`() {
        val (s, me, profile) = setup()
        runBlocking {
            s.modules.meds.saveLab(me, LabResult("Estradiol", 310.0, "pmol/L", at(today.minusDays(25), 9), low = 250.0, high = 600.0))
            s.modules.meds.saveLab(me, LabResult("Estradiol", 640.0, "pmol/L", at(today.minusDays(3), 9), low = 250.0, high = 600.0))
            s.modules.meds.saveLab(me, LabResult("Ferritin", 18.0, "µg/L", at(today.minusDays(2), 9), low = 30.0, high = 200.0))
            s.modules.meds.saveLab(me, LabResult("Vitamin D", 70.0, "nmol/L", at(today.minusDays(40), 9), low = 50.0, high = 125.0)) // before the period
        }
        val both = runBlocking { s.platform.reports.sections(me, profile, from, today, listOf(ReportSectionKey.MEDICATIONS, ReportSectionKey.HORMONES)) }
        val meds = both.single { it.key == ReportSectionKey.MEDICATIONS }
        val hormones = both.single { it.key == ReportSectionKey.HORMONES }
        val inMeds = meds.tables.single { it.title.startsWith("Lab") }
        val inHormones = hormones.tables.single { it.title.startsWith("Lab") }
        assertEquals(listOf("Ferritin"), inMeds.rows.map { it[inMeds.header.indexOf("Test")] })
        assertEquals(listOf("Estradiol"), inHormones.rows.map { it[inHormones.header.indexOf("Test")] })
        val ferritin = inMeds.rows.single()
        assertEquals("Low", ferritin[inMeds.header.indexOf("Flag")])
        assertEquals("30–200", ferritin[inMeds.header.indexOf("Range")])
        val estradiol = inHormones.rows.single()
        assertEquals("High", estradiol[inHormones.header.indexOf("Flag")])
        assertEquals("640 pmol/L", estradiol[inHormones.header.indexOf("Result")])
        assertTrue(estradiol.toString(), estradiol[inHormones.header.indexOf("Previously")].startsWith("310 "))
        // Seen at a glance.
        assertTrue(meds.highlights.joinToString(" "), meds.highlights.any { it.contains("Ferritin 18") && it.contains("Low") })
        assertTrue(hormones.highlights.joinToString(" "), hormones.highlights.any { it.contains("Estradiol 640") && it.contains("High") })

        // Only Medications picked for the report: the hormone result is there, so it appears somewhere.
        val alone = sections(s, me, profile, ReportSectionKey.MEDICATIONS)!!.tables.single { it.title.startsWith("Lab") }
        assertEquals(setOf("Ferritin", "Estradiol"), alone.rows.map { it[alone.header.indexOf("Test")] }.toSet())
        // Only Hormone therapy picked: the other results are there ("Other lab results").
        val hormonesAlone = sections(s, me, profile, ReportSectionKey.HORMONES)!!
        assertTrue(hormonesAlone.tables.any { t -> t.title == "Other lab results" && t.rows.any { it.contains("Ferritin") } })

        // With Hormone therapy off the hormone result is in Medications, so it still appears once.
        val offProfile = profile.copy(modules = profile.modules - Module.HORMONES)
        runBlocking { s.profiles.put(me, offProfile) }
        val all = sections(s, me, offProfile, ReportSectionKey.MEDICATIONS)!!.tables.single { it.title.startsWith("Lab") }
        assertEquals(setOf("Ferritin", "Estradiol"), all.rows.map { it[all.header.indexOf("Test")] }.toSet())
    }

    @Test
    fun `a result typed in and the same one from a medical record are one, and the person's own target gives a range where the lab didn't`() {
        val (s, me, profile) = setup()
        val day = today.minusDays(4)
        runBlocking {
            s.modules.meds.saveLab(me, LabResult("Ferritin", 18.0, "µg/L", at(day, 9)))
            // As a connected record's result is kept: the server's own mark, the lab's range and where it came from.
            val record = LabResult("Ferritin", 18.0, "µg/L", at(day, 10), low = 30.0, high = 200.0, source = "Example Clinic", ref = "record:conn1:obs-1")
            s.entries.put(me, EntryKind.LAB, null, day, record.at, record, LabResult.serializer())
            s.modules.meds.saveLab(me, LabResult("Zinc", 9.0, "µmol/L", at(day, 9)))
            // A test the person set a target for is one of the hormone ones (Hormone therapy's), whatever it's called.
            s.hormones.saveSettings(me, com.health.api.HormoneSettings(targets = listOf(LabTarget("Zinc", "µmol/L", low = 10.0, high = 18.0))))
        }
        // Both sections picked, as the hormone results go to Hormone therapy only when it's in the report too.
        val both = runBlocking { s.platform.reports.sections(me, profile, from, today, listOf(ReportSectionKey.MEDICATIONS, ReportSectionKey.HORMONES)) }
        val meds = both.single { it.key == ReportSectionKey.MEDICATIONS }
        val table = meds.tables.single { it.title.startsWith("Lab") }
        val ferritin = table.rows.filter { it[table.header.indexOf("Test")] == "Ferritin" }
        assertEquals(1, ferritin.size)
        assertEquals("Low", ferritin.single()[table.header.indexOf("Flag")])
        assertEquals("Example Clinic", ferritin.single()[table.header.indexOf("From")])
        assertTrue(table.rows.none { it[table.header.indexOf("Test")] == "Zinc" })
        val hormones = both.single { it.key == ReportSectionKey.HORMONES }.tables.single { it.title.startsWith("Lab") }
        val zinc = hormones.rows.single { it[hormones.header.indexOf("Test")] == "Zinc" }
        assertEquals("10–18", zinc[hormones.header.indexOf("Range")])
        assertEquals("Low", zinc[hormones.header.indexOf("Flag")])
    }

    @Test
    fun `sections with something to say start with it as one to three plain lines`() {
        val (s, me, profile) = setup()
        record(s, me, 1..20)
        runBlocking {
            s.modules.meds.saveLab(me, LabResult("Ferritin", 18.0, "µg/L", at(today.minusDays(2), 9), low = 30.0, high = 200.0))
            s.modules.meds.save(me, com.health.api.Medication("Vitamin D", dose = "1000 IU"))
            s.appointments.save(me, Appointment(at(today.minusDays(6), 10), "Check-up", with = "Dr Example", notes = "Bring last year's results."))
            s.ingest.manualSample(me, Sample(Metric.BODY_TEMPERATURE, at(today.minusDays(3), 9), value = 36.7))
        }
        for (key in listOf(ReportSectionKey.OVERVIEW, ReportSectionKey.SLEEP, ReportSectionKey.ACTIVITY, ReportSectionKey.VITALS, ReportSectionKey.MEDICATIONS, ReportSectionKey.APPOINTMENTS)) {
            val section = sections(s, me, profile, key)
            assertNotNull(key.name, section)
            val lines = section!!.highlights
            assertTrue("$key: $lines", lines.size in 1..3)
            lines.forEach { line ->
                assertTrue("$key: $line", line.isNotBlank() && line.endsWith("."))
                // Plain facts, never a diagnosis or advice.
                assertFalse("$key: $line", Regex("diagnos(is|ed)|you should|see a doctor", RegexOption.IGNORE_CASE).containsMatchIn(line.replace("not diagnoses", "")))
            }
        }
    }

    @Test
    fun `stress is a weekly summary and the notable days, not every day`() {
        val dates = ReportDates(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), ZoneOffset.UTC)
        val month = (1..31).map { n ->
            val summary = when {
                n % 7 == 0 -> "Restored"
                n % 5 == 0 -> "Normal"
                else -> "Stressful"
            }
            StressDay("2026-10-%02d".format(n), stressedMinutes = 100 + n * 3, engagedMinutes = 200, relaxedMinutes = 120, restoredMinutes = 40, summary = summary)
        }
        val tables = StressHooks.tables(month, dates)
        assertEquals(listOf("By week"), tables.take(1).map { it.title })
        assertEquals(5, tables[0].rows.size) // 5 Mondays-weeks from the 1st (a Thursday) to the 31st
        val notable = tables[1]
        assertTrue(notable.title, notable.title.startsWith("Notable days"))
        val calm = month.count { it.summary != "Stressful" }
        // The five most stressful days overall (some may be calm ones already listed) and every calm day.
        val worst = month.sortedByDescending { it.stressedMinutes }.take(5)
        assertEquals((month.filter { it.summary != "Stressful" } + worst).distinct().size, notable.rows.size)
        assertTrue(calm > 0)
        worst.forEach { w -> assertTrue(w.date, notable.rows.any { it.first() == dates.day(w.date) }) }
        val middling = month.first { it.summary == "Stressful" }
        assertTrue(notable.rows.none { it.first() == dates.day(middling.date) })

        // A short run is just listed, with no weekly table.
        val short = StressHooks.tables(month.take(5), dates)
        assertEquals(listOf("Each day"), short.map { it.title })
        assertEquals(5, short.single().rows.size)
    }

    private fun assertNotEquals(unexpected: String, actual: String) = assertTrue("not $unexpected: $actual", unexpected != actual)
}
