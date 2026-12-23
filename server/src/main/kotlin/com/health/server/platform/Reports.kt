package com.health.server.platform

import com.health.api.Profile
import com.health.api.ReportSectionKey
import com.health.api.Units
import com.health.server.ApiError
import com.health.server.Services
import com.health.server.util.Days
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDFont
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** A PDF for a doctor: the period's numbers, feature by feature, in plain words, tables and charts. */
class ReportService(private val services: Services) {
    private val log = LoggerFactory.getLogger("samh.report")

    /** The sections asked for, or (by default) the overview and every feature that's on. */
    fun sectionsFor(profile: Profile, asked: Set<ReportSectionKey>?): List<ReportSectionKey> =
        ReportSectionKey.entries.filter { key ->
            if (asked != null) key in asked && (key.module == null || key.module in profile.modules)
            else key.module == null || key.module in profile.modules
        }

    suspend fun sections(userId: String, profile: Profile, from: LocalDate, to: LocalDate, keys: List<ReportSectionKey>): List<ReportSection> {
        val hooks = services.hooks.filter { it.module == null || it.module in profile.modules }
        // Each hook knows which sections are in this report (ReportLabs.Asked): a lab result goes where it'll be seen.
        val made = kotlinx.coroutines.withContext(ReportLabs.Asked(keys.toSet())) {
            hooks.mapNotNull { hook ->
                try {
                    hook.report(userId, profile, from, to)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.warn("A report section failed: {}", e.message, e)
                    null
                }
            }
        }
        // Two features can share a section (food and drinks; the cycle and life stages): they go together.
        return keys.mapNotNull { key ->
            made.filter { it.key == key }.takeIf { it.isNotEmpty() }?.let { parts ->
                ReportSection(key, parts.flatMap { it.summary }, parts.flatMap { it.tables }, parts.flatMap { it.charts }, parts.flatMap { it.highlights })
            }
        }
    }

    suspend fun pdf(userId: String, from: LocalDate, to: LocalDate, asked: Set<ReportSectionKey>?): ByteArray {
        if (from.isAfter(to)) throw ApiError.badRequest("The start comes after the end")
        if (ChronoUnit.DAYS.between(from, to) > 730) throw ApiError.badRequest("A report covers two years at most")
        val profile = services.profiles.get(userId)
        val user = services.users.byId(userId) ?: throw ApiError.notFound()
        val zone = Days.zoneOf(profile.timezone)
        val sections = sections(userId, profile, from, to, sectionsFor(profile, asked))
        // The same count the overview gives: days with steps, sleep or a resting heart rate.
        val recorded = try {
            services.trendRows(userId, from, to).count { it.steps != null || it.sleepMinutes != null || it.restingHeartRate != null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        return render(user.displayName, profile.units, from, to, sections, zone, services.clock(), recorded)
    }

    companion object {
        private val TEXT = Color(0x11, 0x18, 0x27)
        private val MUTED = Color(0x4b, 0x55, 0x65)
        private val LINE = Color(0xdd, 0xe2, 0xea)
        private val ZEBRA = Color(0xf4, 0xf6, 0xfb)
        private val COVER = Color(0xec, 0xe6, 0xff)
        private val COVER_2 = Color(0xdc, 0xf7, 0xec)
        private val BAND = Color(0xe3, 0xf6, 0xee)
        /** The web app's chart colours in the light Aurora theme (--c1, --c2, --c3). */
        val SERIES = listOf(Color(0x6a, 0x3f, 0xd6), Color(0x00, 0x80, 0x5e), Color(0xc2, 0x41, 0x0c))

        /** What the first page's "At a glance" may hold, in lines, so it stays one page. */
        private const val GLANCE_LINES = 14
        private const val GLANCE_PER_SECTION = 3

        /**
         * The report, as PDF bytes. The first page carries a contents list with page numbers, which
         * are only known once the sections are laid out: so the report is laid out again with the
         * numbers the last pass found, until they agree (the front page is the same size either way,
         * so that is the second pass).
         */
        fun render(
            name: String, units: Units, from: LocalDate, to: LocalDate, sections: List<ReportSection>, zone: ZoneId, now: Long,
            recordedDays: Int? = null,
        ): ByteArray {
            var starts: Map<ReportSectionKey, Int> = emptyMap()
            var built = build(name, units, from, to, sections, zone, now, recordedDays, starts)
            repeat(3) {
                if (built.starts == starts) return built.bytes
                starts = built.starts
                built = build(name, units, from, to, sections, zone, now, recordedDays, starts)
            }
            return built.bytes
        }

        private class Built(val bytes: ByteArray, val starts: Map<ReportSectionKey, Int>)

        private fun build(
            name: String, units: Units, from: LocalDate, to: LocalDate, sections: List<ReportSection>, zone: ZoneId, now: Long,
            recordedDays: Int?, starts: Map<ReportSectionKey, Int>,
        ): Built {
            PDDocument().use { doc ->
                // Not under /fonts: the Android app's tests have the server on their classpath, and Robolectric reads /fonts as Android's own.
                val regular = loadFont(doc, "/report-fonts/Lexend-Regular.ttf") ?: PDType1Font(Standard14Fonts.FontName.HELVETICA)
                val bold = loadFont(doc, "/report-fonts/Lexend-SemiBold.ttf") ?: PDType1Font(Standard14Fonts.FontName.HELVETICA_BOLD)
                val size = if (units == Units.IMPERIAL) PDRectangle.LETTER else PDRectangle.A4
                val pdf = Layout(doc, size, regular, bold)
                pdf.cover(name, from, to, now, zone)
                pdf.note()
                if (sections.isEmpty()) {
                    pdf.paragraph("Nothing to show for this period.", regular, 11f, MUTED)
                } else {
                    pdf.glance(from, to, sections, recordedDays)
                    pdf.contents(sections, starts)
                    sections.forEach { pdf.section(it, zone) }
                }
                pdf.finish()
                pdf.decorate("Made with SuperAwesomeMagicalHealth · $name · ${Say.range(from, to)}")
                return Built(ByteArrayOutputStream().also { doc.save(it) }.toByteArray(), pdf.starts.toMap())
            }
        }

        private fun loadFont(doc: PDDocument, path: String): PDFont? =
            runCatching { ReportService::class.java.getResourceAsStream(path)?.use { PDType0Font.load(doc, it) } }.getOrNull()

        /** Does a table column read as numbers (so it lines up on the right)? Blank and dash cells don't count either way. */
        private val NUMERIC = Regex("""^[+\-−–]?\d[\d.,:/]*(\s?[hms]\s?\d*[ms]?)?(\s?[%A-Za-zµ°/]{1,9})?$""")

        internal fun isNumeric(column: List<String>): Boolean {
            val cells = column.map { it.trim() }.filter { it.isNotEmpty() && it != "–" && it != "-" && it != "—" }
            return cells.isNotEmpty() && cells.all { NUMERIC.matches(it) }
        }
    }

    /** How a table sits: column widths, which columns are right-aligned, and each row's wrapped cell lines. */
    private class Plan(val widths: List<Float>, val right: List<Boolean>, val cells: List<List<List<String>>>, val heights: List<Float>)

    private class Layout(val doc: PDDocument, val size: PDRectangle, val regular: PDFont, val bold: PDFont) {
        val margin = 48f
        val width = size.width - 2 * margin
        private val top = size.height - margin
        private val bottomLimit = margin + 28f
        private val usable = top - bottomLimit
        private var cs: PDPageContentStream? = null
        var y = 0f
        private val glyphs = HashMap<Pair<PDFont, Char>, Boolean>()

        /** The section each page belongs to, for the running header (null on the cover). */
        val pageLabels = mutableListOf<String?>()
        private var currentLabel = "Summary"
        /** The page each section's heading is on (1-based). */
        val starts = LinkedHashMap<ReportSectionKey, Int>()

        private val out: PDPageContentStream get() = cs ?: newPage().let { cs!! }

        /** Nothing drawn on this page yet. */
        private val fresh: Boolean get() = cs != null && y >= top - 0.5f

        fun newPage() {
            cs?.close()
            val p = PDPage(size)
            pageLabels += if (doc.numberOfPages == 0) null else currentLabel
            doc.addPage(p)
            cs = PDPageContentStream(doc, p)
            y = top
        }

        fun finish() { cs?.close(); cs = null }

        /** Room for [height] more, or a new page (never a second one in a row: a block taller than a page just runs on). */
        fun ensure(height: Float) { if (cs == null || (y - height < bottomLimit && !fresh)) newPage() }

        /** Only characters the font can draw (Lexend covers Latin; anything else becomes "?"). */
        fun clean(text: String, font: PDFont): String = text.map { c ->
            when {
                c == '\n' || c == '\t' -> ' '
                glyphs.getOrPut(font to c) { runCatching { font.encode(c.toString()); true }.getOrDefault(false) } -> c
                else -> '?'
            }
        }.joinToString("")

        fun widthOf(text: String, font: PDFont, pt: Float) = font.getStringWidth(clean(text, font)) / 1000f * pt

        fun text(text: String, font: PDFont, pt: Float, x: Float, atY: Float, color: Color = TEXT) {
            val s = out
            s.beginText()
            s.setFont(font, pt)
            s.setNonStrokingColor(color)
            s.newLineAtOffset(x, atY)
            show(s, clean(text, font))
            s.endText()
        }

        /**
         * Shows text without the font's ligatures ("fi", "fl", "ff"): the drawn ligature glyph has no
         * Unicode behind it, so copying or searching the PDF would lose those letters.
         */
        private fun show(s: PDPageContentStream, text: String) {
            text.split(LIGATURE).forEach { if (it.isNotEmpty()) s.showText(it) }
        }

        fun textRight(text: String, font: PDFont, pt: Float, rightX: Float, atY: Float, color: Color = TEXT) =
            text(text, font, pt, rightX - widthOf(text, font, pt), atY, color)

        fun fill(x: Float, atY: Float, w: Float, h: Float, color: Color) {
            out.setNonStrokingColor(color)
            out.addRect(x, atY, w, h)
            out.fill()
        }

        fun roundFill(x: Float, atY: Float, w: Float, h: Float, r: Float, color: Color) {
            val s = out
            val k = 0.5523f * r
            s.setNonStrokingColor(color)
            s.moveTo(x + r, atY)
            s.lineTo(x + w - r, atY)
            s.curveTo(x + w - r + k, atY, x + w, atY + r - k, x + w, atY + r)
            s.lineTo(x + w, atY + h - r)
            s.curveTo(x + w, atY + h - r + k, x + w - r + k, atY + h, x + w - r, atY + h)
            s.lineTo(x + r, atY + h)
            s.curveTo(x + r - k, atY + h, x, atY + h - r + k, x, atY + h - r)
            s.lineTo(x, atY + r)
            s.curveTo(x, atY + r - k, x + r - k, atY, x + r, atY)
            s.fill()
        }

        fun line(x1: Float, y1: Float, x2: Float, y2: Float, color: Color, lineWidth: Float = 0.6f) {
            out.setStrokingColor(color)
            out.setLineWidth(lineWidth)
            out.moveTo(x1, y1)
            out.lineTo(x2, y2)
            out.stroke()
        }

        fun wrap(text: String, font: PDFont, pt: Float, maxWidth: Float): List<String> {
            val lines = mutableListOf<String>()
            var current = ""
            text.split(' ').filter { it.isNotEmpty() }.forEach { word ->
                val next = if (current.isEmpty()) word else "$current $word"
                if (widthOf(next, font, pt) <= maxWidth || current.isEmpty()) current = next
                else { lines += current; current = word }
            }
            if (current.isNotEmpty()) lines += current
            return lines
        }

        fun paragraph(text: String, font: PDFont, pt: Float, color: Color = TEXT, indent: Float = 0f) {
            wrap(text, font, pt, width - indent).forEach { l ->
                ensure(pt * 1.45f)
                y -= pt * 1.45f
                text(l, font, pt, margin + indent, y, color)
            }
        }

        // ------------------------------------------------------------ the first page

        fun cover(name: String, from: LocalDate, to: LocalDate, now: Long, zone: ZoneId) {
            newPage()
            val band = 92f
            fill(margin, top - band, width, band, COVER)
            fill(margin + width * 0.62f, top - band, width * 0.38f, band, COVER_2)
            text("Health report", bold, 22f, margin + 22, top - 36)
            text(name, regular, 13f, margin + 22, top - 56)
            text(Say.range(from, to), regular, 10f, margin + 22, top - 72, MUTED)
            val made = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
            text("Made ${Say.date(made)}", regular, 8.5f, margin + 22, top - 85, MUTED)
            y = top - band - 6f
        }

        /** Where the numbers come from, for a doctor reading it. */
        fun note() {
            y -= 4f
            paragraph(
                "Made from what the person's devices recorded and what they entered themselves in SuperAwesomeMagicalHealth. " +
                    "Scores compare each day with the person's own recent days: a guide for a conversation, not a diagnosis. " +
                    "A gap may only mean a device was not worn.",
                regular, 8.5f, MUTED,
            )
        }

        private fun subheading(title: String, needs: Float) {
            ensure(30f + needs)
            y -= 24f
            text(title, bold, 12.5f, margin, y)
            y -= 6f
            line(margin, y, margin + width, y, LINE, 0.8f)
        }

        fun glance(from: LocalDate, to: LocalDate, sections: List<ReportSection>, recordedDays: Int?) {
            subheading("At a glance", 60f)
            val days = ChronoUnit.DAYS.between(from, to).toInt() + 1
            val tiles = buildList {
                add(days.toString() to if (days == 1) "day in this report" else "days in this report")
                recordedDays?.let { add(it.toString() to "days with something recorded") }
                add(sections.size.toString() to if (sections.size == 1) "section" else "sections")
            }
            val gap = 10f
            val w = (width - gap * (tiles.size - 1)) / tiles.size
            val h = 38f
            y -= 12f
            tiles.forEachIndexed { i, (big, small) ->
                val x = margin + i * (w + gap)
                roundFill(x, y - h, w, h, 6f, ZEBRA)
                text(big, bold, 15f, x + 12f, y - 18f, SERIES[0])
                text(small, regular, 8f, x + 12f, y - 31f, MUTED)
            }
            y -= h

            var used = 0
            var full = false
            val bullet = 11f
            for (s in sections) {
                if (full) break
                val picked = mutableListOf<List<String>>()
                for (h in s.highlights.map { it.trim() }.filter { it.isNotEmpty() }.take(GLANCE_PER_SECTION)) {
                    val lines = wrap(h, regular, 9.5f, width - bullet)
                    if (used > 0 && used + lines.size > GLANCE_LINES) { full = true; break }
                    picked += lines
                    used += lines.size
                }
                if (picked.isEmpty()) continue
                ensure(14f + 13f * picked.first().size + 6f)
                y -= 16f
                text(s.key.label, bold, 9.5f, margin, y, SERIES[0])
                picked.forEach { lines ->
                    lines.forEachIndexed { i, l ->
                        ensure(13f)
                        y -= 13f
                        if (i == 0) fill(margin + 2f, y + 3f, 2.8f, 2.8f, SERIES[1])
                        text(l, regular, 9.5f, margin + bullet, y)
                    }
                }
                if (used >= GLANCE_LINES) full = true
            }
        }

        fun contents(sections: List<ReportSection>, starts: Map<ReportSectionKey, Int>) {
            val rowH = 14f
            val columns = if (sections.size > 8) 2 else 1
            val rows = ceil(sections.size / columns.toDouble()).toInt()
            subheading("Contents", min(rows * rowH + 8f, usable - 40f))
            y -= 6f
            val gap = 28f
            val colW = (width - gap * (columns - 1)) / columns
            val topY = y
            for (r in 0 until rows) {
                val rowY = topY - (r + 1) * rowH
                for (c in 0 until columns) {
                    val s = sections.getOrNull(c * rows + r) ?: continue
                    val x = margin + c * (colW + gap)
                    text(s.key.label, regular, 9.5f, x, rowY)
                    val page = starts[s.key]?.toString() ?: ""
                    textRight(page, bold, 9.5f, x + colW, rowY, SERIES[0])
                    val from = x + widthOf(s.key.label, regular, 9.5f) + 5f
                    val to = x + colW - widthOf(page, bold, 9.5f) - 5f
                    if (to > from) {
                        out.setLineDashPattern(floatArrayOf(0.7f, 2.3f), 0f)
                        line(from, rowY + 2.5f, to, rowY + 2.5f, LINE, 0.8f)
                        out.setLineDashPattern(floatArrayOf(), 0f)
                    }
                }
            }
            y = topY - rows * rowH - 4f
        }

        // ------------------------------------------------------------ sections

        fun section(section: ReportSection, zone: ZoneId) {
            val label = section.key.label
            val summary = section.summary.filter { it.isNotBlank() }
            val charts = section.charts.mapNotNull { drawable(it) }
            val tables = section.tables.filter { it.rows.isNotEmpty() && it.header.isNotEmpty() }
            val summaryHeight = summary.sumOf { wrap(it, regular, 10.5f, width).size } * 10.5f * 1.45f
            val lead = charts.firstOrNull()?.let { chartBlock(it) } ?: tables.firstOrNull()?.let { tableLead(plan(it)) } ?: 0f
            // The heading stays with its first lines and the first chart or table (when the lines are few).
            val block = min(HEADING + (if (summaryHeight <= 70f) summaryHeight + lead else min(summaryHeight, 44f)), usable)
            if (cs != null && !fresh && y - bottomLimit < usable / 3f) newPage() else ensure(block)

            currentLabel = label
            if (fresh) pageLabels[pageLabels.lastIndex] = label
            starts.putIfAbsent(section.key, doc.numberOfPages)
            y -= if (fresh) 16f else 26f
            text(label, bold, 16f, margin, y)
            y -= 7f
            line(margin, y, margin + width, y, SERIES[0], 1.2f)
            y -= 2f
            summary.forEach { paragraph(it, regular, 10.5f) }
            charts.forEach { chart(it, zone) }
            tables.forEach { table(it) }
        }

        // ------------------------------------------------------------ tables

        private fun plan(table: ReportTable): Plan {
            val pt = 9f
            val columns = table.header.size
            val rows = table.rows.map { r -> List(columns) { r.getOrElse(it) { "" } } }
            val right = (0 until columns).map { c -> c > 0 && isNumeric(rows.map { it[c] }) }
            val natural = (0 until columns).map { c ->
                max(widthOf(table.header[c], bold, pt), rows.maxOf { widthOf(it[c], regular, pt) }) + 12f
            }
            // The least a column can take: its header, or its longest word (long text wraps; words don't).
            val least = (0 until columns).map { c ->
                val word = rows.maxOf { r -> r[c].split(' ').maxOfOrNull { widthOf(it, regular, pt) } ?: 0f }
                min(natural[c], max(widthOf(table.header[c], bold, pt), min(word, 90f)) + 12f)
            }
            val widths = when {
                natural.sum() <= width -> natural.map { it * width / natural.sum() }
                least.sum() >= width -> least.map { it * width / least.sum() }
                else -> {
                    val spare = width - least.sum()
                    val want = natural.indices.map { natural[it] - least[it] }
                    least.indices.map { least[it] + spare * want[it] / want.sum() }
                }
            }
            val cells = rows.map { r -> r.mapIndexed { c, cell -> cellLines(cell, widths[c] - 8f, pt) } }
            val heights = cells.map { r -> ROW + (max(1, r.maxOf { it.size }) - 1) * LINE_PT }
            return Plan(widths, right, cells, heights)
        }

        /** At most two lines; the second ends in "…" when there is more. */
        private fun cellLines(text: String, maxWidth: Float, pt: Float): List<String> {
            val lines = wrap(text, regular, pt, maxWidth)
            return when {
                lines.isEmpty() -> listOf("")
                lines.size == 1 -> listOf(fit(lines[0], regular, pt, maxWidth))
                else -> listOf(fit(lines[0], regular, pt, maxWidth), fit(lines.drop(1).joinToString(" "), regular, pt, maxWidth))
            }
        }

        /** A table's title, header row and first two rows: what must fit before it starts. */
        private fun tableLead(plan: Plan) = 18f + ROW + plan.heights.take(2).sum() + 2f

        fun table(table: ReportTable) {
            if (table.rows.isEmpty() || table.header.isEmpty()) return
            val pt = 9f
            val plan = plan(table)
            val widths = plan.widths
            fun header(continued: Boolean) {
                if (continued) ensure(18f + ROW) else ensure(tableLead(plan))
                y -= 18f
                text(table.title + if (continued) " (continued)" else "", bold, 10.5f, margin, y)
                y -= ROW
                var x = margin
                table.header.forEachIndexed { i, h ->
                    val label = fit(h, bold, pt, widths[i] - 8f)
                    if (plan.right[i]) textRight(label, bold, pt, x + widths[i] - 8f, y + 4f, MUTED)
                    else text(label, bold, pt, x + 4f, y + 4f, MUTED)
                    x += widths[i]
                }
                line(margin, y, margin + width, y, LINE)
            }
            header(false)
            plan.cells.forEachIndexed { index, row ->
                val h = plan.heights[index]
                if (y - h < bottomLimit && !fresh) { newPage(); header(true) }
                y -= h
                if (index % 2 == 1) fill(margin, y, width, h, ZEBRA)
                var x = margin
                row.forEachIndexed { i, lines ->
                    lines.forEachIndexed { n, l ->
                        val base = y + h - 11f - n * LINE_PT
                        if (plan.right[i]) textRight(l, regular, pt, x + widths[i] - 8f, base)
                        else text(l, regular, pt, x + 4f, base)
                    }
                    x += widths[i]
                }
            }
            y -= 4f
            table.note?.takeIf { it.isNotBlank() }?.let { note ->
                wrap(note, regular, 7.5f, width).forEach { l ->
                    ensure(10f)
                    y -= 10f
                    text(l, regular, 7.5f, margin, y, MUTED)
                }
                y -= 2f
            }
        }

        private fun fit(text: String, font: PDFont, pt: Float, maxWidth: Float): String {
            if (widthOf(text, font, pt) <= maxWidth) return text
            var cut = text
            while (cut.isNotEmpty() && widthOf("$cut…", font, pt) > maxWidth) cut = cut.dropLast(1)
            return "$cut…"
        }

        // ------------------------------------------------------------ charts

        /** The chart without series that can't be drawn (fewer than two points, or not numbers); null when none can. */
        private fun drawable(chart: ReportChart): ReportChart? {
            val series = chart.series.map { (label, points) -> label to points.filter { it.v.isFinite() }.sortedBy { it.t } }.filter { it.second.size >= 2 }
            return if (series.isEmpty()) null else chart.copy(series = series)
        }

        private fun hasLegend(chart: ReportChart) = chart.series.size > 1 || chart.band != null

        /** Title, plot, date labels and legend. */
        private fun chartBlock(chart: ReportChart) = 18f + 12f + CHART_HEIGHT + 14f + (if (hasLegend(chart)) 18f else 0f) + 10f

        fun chart(chart: ReportChart, zone: ZoneId) {
            ensure(chartBlock(chart))
            y -= 18f
            text(chart.title + if (chart.unit.isNotBlank()) " (${chart.unit})" else "", bold, 10.5f, margin, y)
            val series = chart.series
            val all = series.flatMap { it.second }
            var lo = all.minOf { it.v }
            var hi = all.maxOf { it.v }
            chart.band?.let { lo = min(lo, it.start); hi = max(hi, it.endInclusive) }
            if (hi - lo < 1e-9) { lo -= 1; hi += 1 }
            val step = niceStep((hi - lo) / 4)
            lo = floor(lo / step) * step
            hi = ceil(hi / step) * step
            val t0 = all.minOf { it.t }
            val t1 = max(all.maxOf { it.t }, t0 + DAY_MS)
            val left = margin + 36f
            val right = margin + width - 6f
            val plotTop = y - 12f
            val bottom = plotTop - CHART_HEIGHT
            fun px(t: Long) = left + (right - left) * ((t - t0).toFloat() / (t1 - t0).toFloat())
            fun py(v: Double) = bottom + (plotTop - bottom) * ((v - lo) / (hi - lo)).toFloat()
            chart.band?.let { band -> fill(left, py(band.start), right - left, py(band.endInclusive) - py(band.start), BAND) }
            var tick = lo
            while (tick <= hi + step / 2) {
                val ty = py(tick)
                line(left, ty, right, ty, LINE, 0.5f)
                val label = if (step % 1.0 == 0.0) "%.0f".format(tick) else "%.1f".format(tick)
                text(label, regular, 7.5f, left - 6f - widthOf(label, regular, 7.5f), ty - 2.5f, MUTED)
                tick += step
            }
            dateAxis(t0, t1, left, right, bottom, zone, ::px)
            series.forEachIndexed { i, (_, points) ->
                val color = SERIES[i % SERIES.size]
                out.setStrokingColor(color)
                out.setLineWidth(1.4f)
                points.forEachIndexed { j, p -> if (j == 0) out.moveTo(px(p.t), py(p.v)) else out.lineTo(px(p.t), py(p.v)) }
                out.stroke()
                if (points.size <= 45) points.forEach { p -> fill(px(p.t) - 1.6f, py(p.v) - 1.6f, 3.2f, 3.2f, color) }
            }
            y = bottom - 14f
            if (hasLegend(chart)) {
                y -= 12f
                var x = left
                series.forEachIndexed { i, (label, _) ->
                    fill(x, y - 1f, 8f, 8f, SERIES[i % SERIES.size])
                    text(label, regular, 8f, x + 12f, y, MUTED)
                    x += widthOf(label, regular, 8f) + 28f
                }
                if (chart.band != null) {
                    fill(x, y - 1f, 8f, 8f, BAND)
                    text("Target range", regular, 8f, x + 12f, y, MUTED)
                }
                y -= 6f
            }
            y -= 4f
        }

        /** Three to five evenly spaced dates under the plot (with the year when the chart crosses one). */
        private fun dateAxis(t0: Long, t1: Long, left: Float, right: Float, bottom: Float, zone: ZoneId, px: (Long) -> Float) {
            val first = Instant.ofEpochMilli(t0).atZone(zone).toLocalDate()
            val last = Instant.ofEpochMilli(t1).atZone(zone).toLocalDate()
            val days = (t1 - t0) / DAY_MS
            val n = when {
                days < 7 -> 3
                days < 21 -> 4
                else -> 5
            }
            val years = first.year != last.year
            var previous = ""
            var reached = Float.NEGATIVE_INFINITY
            for (i in 0 until n) {
                val t = t0 + (t1 - t0) * i / (n - 1)
                val day = Instant.ofEpochMilli(t).atZone(zone).toLocalDate()
                val label = if (years) Say.date(day) else Say.shortDate(day)
                if (label == previous) continue
                val w = widthOf(label, regular, 7.5f)
                val x = when (i) {
                    0 -> left
                    n - 1 -> right - w
                    else -> px(t) - w / 2
                }
                if (x < reached + 6f) continue
                line(px(t), bottom, px(t), bottom - 2.5f, LINE, 0.6f)
                text(label, regular, 7.5f, x, bottom - 11f, MUTED)
                previous = label
                reached = x + w
            }
        }

        private fun niceStep(raw: Double): Double {
            if (raw <= 0) return 1.0
            val magnitude = 10.0.pow(floor(log10(raw)))
            val residual = raw / magnitude
            val nice = when {
                residual <= 1 -> 1.0
                residual <= 2 -> 2.0
                residual <= 2.5 -> 2.5
                residual <= 5 -> 5.0
                else -> 10.0
            }
            return nice * magnitude
        }

        // ------------------------------------------------------------ on every page

        /** The footer (name, period, page) and, after the first page, the section's name at the top right. */
        fun decorate(label: String) {
            val count = doc.numberOfPages
            doc.pages.forEachIndexed { index, p ->
                PDPageContentStream(doc, p, PDPageContentStream.AppendMode.APPEND, true, true).use { s ->
                    s.setStrokingColor(LINE)
                    s.setLineWidth(0.5f)
                    s.moveTo(margin, margin + 6f)
                    s.lineTo(margin + width, margin + 6f)
                    s.stroke()
                    s.beginText()
                    s.setFont(regular, 7.5f)
                    s.setNonStrokingColor(MUTED)
                    s.newLineAtOffset(margin, margin - 6f)
                    show(s, clean(label, regular))
                    s.endText()
                    val pageText = "Page ${index + 1} of $count"
                    s.beginText()
                    s.setFont(regular, 7.5f)
                    s.newLineAtOffset(margin + width - widthOf(pageText, regular, 7.5f), margin - 6f)
                    s.showText(pageText)
                    s.endText()
                    pageLabels.getOrNull(index)?.let { section ->
                        val shown = clean(section.uppercase(), bold)
                        val spacing = 0.8f
                        val w = widthOf(shown, bold, 7f) + spacing * shown.length
                        s.beginText()
                        s.setFont(bold, 7f)
                        s.setCharacterSpacing(spacing)
                        s.setNonStrokingColor(SERIES[0])
                        s.newLineAtOffset(margin + width - w + spacing, size.height - 30f)
                        show(s, shown)
                        s.endText()
                    }
                }
            }
        }

        private companion object {
            const val ROW = 15f
            const val LINE_PT = 10.5f
            const val HEADING = 44f
            const val CHART_HEIGHT = 120f
            const val DAY_MS = 86_400_000L
            val LIGATURE = Regex("(?<=[fF])(?=[filFIL])")
        }
    }
}
