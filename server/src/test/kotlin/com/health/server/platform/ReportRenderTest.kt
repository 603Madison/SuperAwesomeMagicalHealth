package com.health.server.platform

import com.health.api.Point
import com.health.api.ReportSectionKey
import com.health.api.Units
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.apache.pdfbox.text.TextPosition
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

/** The PDF renderer on hand-made sections (made-up data, no database). */
class ReportRenderTest {
    private val zone = ZoneOffset.UTC
    private val from = LocalDate.of(2026, 9, 7)
    private val to = LocalDate.of(2026, 12, 6)
    private val now = to.atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

    private fun render(sections: List<ReportSection>, from: LocalDate = this.from, to: LocalDate = this.to, recorded: Int? = 61, units: Units = Units.METRIC) =
        ReportService.render("Sam Example", units, from, to, sections, zone, now, recorded)

    private fun pages(bytes: ByteArray): List<String> = Loader.loadPDF(bytes).use { doc ->
        (1..doc.numberOfPages).map { p -> PDFTextStripper().apply { startPage = p; endPage = p; sortByPosition = true }.getText(doc) }
    }

    private fun allText(bytes: ByteArray) = flat(pages(bytes).joinToString(" "))

    private fun flat(text: String) = text.replace(Regex("\\s+"), " ")

    private fun series(days: Int, start: LocalDate = to.minusDays(days - 1L), base: Double = 60.0) =
        (0 until days).map { Point(start.plusDays(it.toLong()).atTime(12, 0).toInstant(ZoneOffset.UTC).toEpochMilli(), base + (it * 7 % 11) - 5.0) }

    private fun rows(n: Int) = (1..n).map { listOf(to.minusDays(n - it.toLong()).toString(), "${6000 + it * 37 % 3000}", "${55 + it % 9} bpm", "Note $it") }

    /** Every key, with a chart, tables (one of 90 rows) and highlights: for the sample and the long-report check. */
    private fun everything(): List<ReportSection> = ReportSectionKey.entries.mapIndexed { i, key ->
        ReportSection(
            key,
            summary = listOf("${key.label}: made-up summary of the period, in plain words, long enough to wrap onto a second line when it needs to. ".repeat(1 + i % 2)),
            tables = listOf(
                ReportTable("${key.label} each day", listOf("Day", "Steps", "Resting heart rate", "Notes"), rows(if (key == ReportSectionKey.STRESS) 90 else 6 + i * 2), note = if (i % 3 == 0) "Made-up note about what a column means." else null),
            ) + if (i % 4 == 1) listOf(ReportTable("Medicines", listOf("Name", "Dose"), listOf(listOf("Example tablet", "One tablet by mouth twice a day, with food, and a second long line of directions that goes on and on until it must be cut short somewhere sensible and then some more words"), listOf("Other", "5 mg")))) else emptyList(),
            charts = listOf(
                ReportChart("${key.label} trend", "bpm", listOf("Morning" to series(60), "Evening" to series(60, base = 70.0)), band = if (i % 2 == 0) 55.0..75.0 else null),
            ) + if (i % 5 == 2) listOf(ReportChart("One series", "", listOf("Only" to series(60, base = 20.0)))) else emptyList(),
            highlights = if (i % 3 == 2) emptyList() else listOf("${key.label}: first made-up highlight, a number and what it means.", "Second highlight for ${key.label}.", "Third one.", "Fourth, which must not show."),
        )
    }

    @Test
    fun `the first page has the period, highlights grouped by section, and a contents list whose numbers are right`() {
        val sections = everything()
        val all = pages(render(sections))
        val first = all[0]
        assertTrue(first.contains("Health report"))
        assertTrue(first.contains("Sam Example"))
        assertTrue(first.contains("At a glance"))
        assertTrue(first.contains("Contents"))
        assertTrue(first.contains("not a diagnosis"))
        assertTrue(first.contains("days with something recorded"))
        assertTrue(first.contains("61"))
        assertTrue(first.contains("91")) // days in the period
        // Each highlight shows at most three per section, and never a fourth.
        assertFalse(first.contains("Fourth, which must not show."))
        assertTrue(first.contains("first made-up highlight"))
        // A section with no highlights has no group.
        val glance = first.substringAfter("At a glance").substringBefore("Contents")
        assertFalse(glance.contains("Activity"))
        assertTrue(glance.contains("Overview"))
        // The contents hold each section with the page its heading is really on.
        val contents = flat(first.substringAfter("Contents"))
        sections.forEach { s ->
            val shown = Regex("""\b${Regex.escape(s.key.label)} (\d+)\b""").find(contents)?.groupValues?.get(1)?.toInt()
            assertTrue("${s.key.label} is in the contents", shown != null)
            val onPage = all.indexOfFirst { page -> page.lines().any { it.trim() == s.key.label } && !page.contains("Contents") } + 1
            assertEquals("${s.key.label}'s page", onPage, shown)
        }
    }

    @Test
    fun `the glance holds about fourteen lines of highlights`() {
        val many = ReportSectionKey.entries.map { ReportSection(it, listOf("x"), highlights = listOf("One for ${it.label}.", "Two.", "Three.")) }
        val first = pages(render(many))[0]
        val lines = first.substringAfter("At a glance").substringBefore("Contents").lines().count { it.trim() in setOf("Two.", "Three.") || it.trim().startsWith("One for") }
        assertTrue("at most 14 highlight lines, got $lines", lines in 1..14)
    }

    @Test
    fun `no highlights still gives the period and contents on one page`() {
        val first = pages(render(listOf(ReportSection(ReportSectionKey.SLEEP, listOf("Slept 8h on average.")), ReportSection(ReportSectionKey.ACTIVITY, listOf("Steps."))), recorded = null))[0]
        assertTrue(first.contains("At a glance"))
        assertTrue(first.contains("days in this report"))
        assertFalse(first.contains("days with something recorded"))
        assertTrue(first.contains("Contents"))
        assertTrue(first.contains("Sleep"))
    }

    @Test
    fun `an empty report has the cover and a plain line`() {
        val all = pages(render(emptyList()))
        assertEquals(1, all.size)
        assertTrue(all[0].contains("Health report"))
        assertTrue(all[0].contains("Nothing to show for this period."))
        assertFalse(all[0].contains("Contents"))
    }

    @Test
    fun `a very long report over two years renders, with a running header and no heading left alone`() {
        val long = render(everything(), LocalDate.of(2024, 12, 7), to)
        val all = pages(long)
        assertTrue(all.size > 10)
        assertTrue(all[0].contains("Page 1 of ${all.size}"))
        // The running header: the section's name, small caps, from the second page on (and none on the first).
        assertFalse(all[0].contains("STRESS AND RESILIENCE"))
        assertTrue(all.drop(1).all { page -> ReportSectionKey.entries.any { page.contains(it.label.uppercase()) } })
        // A heading is never the last thing on a page.
        val labels = ReportSectionKey.entries.map { it.label }.toSet()
        all.forEachIndexed { i, page ->
            val body = page.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("Made with") && !it.startsWith("Page ") }
            assertFalse("Page ${i + 1} ends on a heading: ${body.lastOrNull()}", body.lastOrNull() in labels)
        }
        // A long table continues over pages with its title and header row again.
        val stress = all.filter { it.contains("Stress and resilience each day") }
        assertTrue(stress.size >= 2)
        assertTrue(all.any { it.contains("Stress and resilience each day (continued)") })
        assertTrue(all.count { it.contains("Resting heart rate") } > stress.size)
    }

    @Test
    fun `long cell text wraps onto a second line instead of being cut`() {
        val dose = "One tablet by mouth twice a day with food"
        val table = ReportTable("Medicines", listOf("Name", "Dose", "Purpose"), listOf(listOf("Example", dose, "Made up purpose that is rather long as well, for a doctor to read"), listOf("Other", "5 mg", "Tiny")))
        val text = allText(render(listOf(ReportSection(ReportSectionKey.MEDICATIONS, listOf("Two."), tables = listOf(table)))))
        assertFalse(text.contains("…"))
        assertTrue(text.contains("food"))
        assertTrue(text.contains("doctor") && text.contains("read"))
        // More than two lines is cut with an ellipsis, never run on.
        val huge = ReportTable("Notes", listOf("Day", "Note"), listOf(listOf("Mon", "word ".repeat(120))))
        val cut = allText(render(listOf(ReportSection(ReportSectionKey.SYMPTOMS, listOf("x"), tables = listOf(huge)))))
        assertTrue(cut.contains("…"))
    }

    @Test
    fun `numbers line up on the right and a table can carry a note`() {
        val table = ReportTable("Numbers", listOf("Day", "Steps"), listOf(listOf("Mon", "5"), listOf("Tue", "1,234"), listOf("Wed", "98"), listOf("Thu", "12")), note = "Steps from the ring, whole days only.")
        val bytes = render(listOf(ReportSection(ReportSectionKey.ACTIVITY, listOf("x"), tables = listOf(table))))
        assertTrue(flat(pages(bytes).joinToString(" ")).contains("Steps from the ring, whole days only."))
        val rights = mutableMapOf<String, Float>()
        Loader.loadPDF(bytes).use { doc ->
            val stripper = object : PDFTextStripper() {
                override fun writeString(text: String, textPositions: MutableList<TextPosition>) {
                    if (text.trim() in setOf("5", "1,234", "98", "12")) rights[text.trim()] = textPositions.last().x + textPositions.last().width
                    super.writeString(text, textPositions)
                }
            }
            stripper.getText(doc)
        }
        assertEquals(4, rights.size)
        val max = rights.values.max()
        assertTrue("right edges line up: $rights", rights.values.all { max - it < 0.5f })
        assertTrue(ReportService.isNumeric(listOf("8h 7m", "5h 29m", "–", "")))
        assertTrue(ReportService.isNumeric(listOf("198.4 lb", "62 bpm", "120/80")))
        assertFalse(ReportService.isNumeric(listOf("2026-11-17", "2026-11-18")))
        assertFalse(ReportService.isNumeric(listOf("Stressful", "Normal")))
    }

    @Test
    fun `charts label the dates along the bottom, with the year across a year boundary`() {
        val within = ReportChart("Pulse", "bpm", listOf("Resting" to series(60)))
        val text = allText(render(listOf(ReportSection(ReportSectionKey.VITALS, listOf("x"), charts = listOf(within)))))
        // Five dates: the first and last day of the data and three between.
        assertTrue(text.contains("8 Oct")) // the first of the 60 days ends 6 Dec
        assertTrue(text.contains("6 Dec"))
        assertEquals(5, Regex("""\d{1,2} (Oct|Nov|Dec)(?! \d{4})""").findAll(text.substringAfter("Pulse (bpm)").substringBefore("Page 2")).count().coerceAtMost(5))
        val across = ReportChart("Weight", "kg", listOf("Weight" to series(100, start = LocalDate.of(2025, 12, 1))))
        val crossText = allText(render(listOf(ReportSection(ReportSectionKey.BODY, listOf("x"), charts = listOf(across)))))
        assertTrue(crossText.contains("1 Dec 2025"))
        assertTrue(crossText.contains("2026"))
    }

    @Test
    fun `a chart names its target range and survives series with fewer than two points`() {
        val banded = ReportChart("Pitch", "Hz", listOf("Pitch" to series(30)), band = 55.0..65.0)
        val none = ReportChart("Empty chart", "", listOf("A" to emptyList(), "B" to listOf(Point(1L, 1.0))))
        val mixed = ReportChart("Mixed", "", listOf("One" to listOf(Point(1_700_000_000_000L, 3.0)), "Two" to series(10)))
        val text = allText(render(listOf(ReportSection(ReportSectionKey.TRANSITION, listOf("x"), charts = listOf(banded, none, mixed)))))
        assertTrue(text.contains("Target range"))
        assertFalse(text.contains("Empty chart"))
        assertTrue(text.contains("Mixed"))
        assertFalse(text.contains("One Two"))
    }

    @Test
    fun `characters the font cannot draw become question marks`() {
        val text = allText(render(listOf(ReportSection(ReportSectionKey.MIND, listOf("Felt 日本 fine."), tables = listOf(ReportTable("T", listOf("A"), listOf(listOf("日"))))))))
        assertTrue(text, text.contains("Felt ?? fine."))
    }

    @Test
    fun `a section is not started in the last third of a page with a lot to put there`() {
        // Many short sections: each heading is followed by its first line on the same page.
        val sections = ReportSectionKey.entries.map { ReportSection(it, listOf("Line one for ${it.label}."), tables = listOf(ReportTable("Table ${it.label}", listOf("Day", "N"), rows(8).map { r -> r.take(2) }))) }
        val all = pages(render(sections))
        all.forEach { page ->
            page.lines().map { it.trim() }.forEachIndexed { i, l ->
                if (ReportSectionKey.entries.any { it.label == l } && !page.contains("Contents")) {
                    assertTrue("a heading is followed by its summary: $l", page.lines().map { it.trim() }.getOrNull(i + 1)?.startsWith("Line one") == true)
                }
            }
        }
    }

    /** Not a test: writes a sample report for looking at (run with SAMH_REPORT_SAMPLE=path). */
    @Test
    fun sample() {
        val out = System.getenv("SAMH_REPORT_SAMPLE") ?: return
        File(out).writeBytes(render(everything(), units = Units.METRIC))
        File("$out.letter.pdf").writeBytes(render(everything().take(5), units = Units.IMPERIAL))
    }
}
