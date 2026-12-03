package com.health.app.ui.tracking

import com.health.api.AlertKind
import com.health.api.Fields
import com.health.api.IllnessCheckIn
import com.health.api.IllnessCourse
import com.health.api.IllnessEpisode
import com.health.api.IllnessHelp
import com.health.api.IllnessOverview
import com.health.api.IllnessPicture
import com.health.api.IllnessSymptom
import com.health.api.IllnessTrend
import com.health.api.IllnessView
import com.health.api.Module
import com.health.api.NowAction
import com.health.api.NowItem
import com.health.api.NowKind
import com.health.api.QuickAction
import com.health.app.ui.care.CareActionKind
import com.health.app.ui.care.CareArea
import com.health.app.ui.care.CareCards
import com.health.app.ui.care.CareContext
import com.health.app.ui.care.CareData
import com.health.app.ui.care.CarePart
import com.health.app.ui.care.CareParts
import com.health.app.ui.today.TodayLayout
import com.health.app.ui.today.TodayRows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/** Feeling ill on the phone: Care's line, the check-in's chips and words, temperatures, and where it's opened from. */
class IllnessLogicTest {
    init {
        Locale.setDefault(Locale.US)
    }

    private fun view(change: (IllnessView) -> IllnessView = { it }) = change(
        IllnessView(
            episode = IllnessEpisode(onset = 0, id = "i1"),
            picture = IllnessPicture(headline = "Most like a cold"),
            course = IllnessCourse(day = 3, stage = "Usually the worst days", trend = IllnessTrend.EASING, trendText = "Easing", aroundOthers = ""),
            help = IllnessHelp("Call your local emergency number now if you have:", emptyList(), "Call a doctor today if:", emptyList()),
            line = "Feeling ill · day 3 · most like a cold · easing",
        ),
    )

    @Test
    fun `Care's line has the day on top and the picture and trend under it`() {
        assertEquals("Feeling ill · day 3" to "most like a cold · easing", IllnessText.careLine(view()))
        assertEquals("Usually the worst days", IllnessText.careLine(view { it.copy(line = "Feeling ill · day 1") }).second)
        assertTrue(IllnessText.checkInDue(view()))
        assertFalse(IllnessText.checkInDue(view { it.copy(checkedInToday = true) }))
        assertFalse(IllnessText.checkInDue(view { it.copy(episode = it.episode.copy(end = 5)) }))
    }

    @Test
    fun `a symptom's chip goes none, a little, quite bad, very bad, then none`() {
        assertEquals(listOf(1, 2, 3, 0), listOf(null, 1, 2, 3).map(IllnessText::nextLevel))
        var s = emptyMap<String, Int>()
        repeat(3) { s = IllnessText.tapped(s, IllnessSymptom.COUGH) }
        assertEquals(mapOf("COUGH" to 3), s)
        assertEquals(emptyMap<String, Int>(), IllnessText.tapped(s, IllnessSymptom.COUGH))
    }

    @Test
    fun `how unwell a check-in says, and its words worst first`() {
        val c = IllnessCheckIn(1, symptoms = mapOf("SORE_THROAT" to 1, "COUGH" to 2), other = listOf("earache"), feeling = 2)
        assertEquals(6, IllnessText.load(c))
        assertEquals("Cough (quite bad), sore throat (a little), earache", IllnessText.symptomWords(c))
        assertEquals("No symptoms", IllnessText.symptomWords(IllnessCheckIn(1)))
    }

    @Test
    fun `today's check-in starts from the last one's symptoms, not what helped`() {
        val last = IllnessCheckIn(1, symptoms = mapOf("COUGH" to 2), other = listOf("earache"), feeling = 2, temperatureC = 38.2, helps = listOf("rest"))
        assertEquals(IllnessCheckIn(99, symptoms = mapOf("COUGH" to 2), other = listOf("earache")), IllnessText.startFrom(last, 99))
        assertEquals(IllnessCheckIn(5), IllnessText.startFrom(null, 5))
    }

    @Test
    fun `temperatures in the person's units, and back to celsius`() {
        assertEquals("38 °C", IllnessText.temperature(38.0, false))
        assertEquals("38.6 °C", IllnessText.temperature(38.55, false))
        assertEquals("100.4 °F", IllnessText.temperature(38.0, true))
        assertEquals(38.5, IllnessText.toCelsius("38,5", false)!!, 0.0)
        assertEquals(38.0, IllnessText.toCelsius("100.4", true)!!, 0.001)
        assertNull(IllnessText.toCelsius("", false))
        assertNull(IllnessText.toCelsius("12", false))
    }

    @Test
    fun `what helped, most often first`() {
        val list = listOf(IllnessCheckIn(1, helps = listOf("rest", "fluids")), IllnessCheckIn(2, helps = listOf("rest")))
        assertEquals(listOf("rest" to 2, "fluids" to 1), IllnessText.helped(list))
    }

    @Test
    fun `the alerts that offer to start tracking, and the routes`() {
        assertTrue(IllnessText.startsFrom(AlertKind.GETTING_SICK))
        assertTrue(IllnessText.startsFrom(AlertKind.POSSIBLE_FEVER))
        assertFalse(IllnessText.startsFrom(AlertKind.IRREGULAR_RHYTHM))
        assertEquals("illness?start=1700000000000", IllnessText.startRoute(1_700_000_000_000))
        assertEquals("illness?id=i9", IllnessText.pastRoute("i9"))
        assertEquals("care", com.health.app.ui.tabOf(IllnessText.CHECK_IN_ROUTE))
    }

    @Test
    fun `Right now's check-in opens the page's check-in, and the + offers it`() {
        val item = NowItem(
            "illness:i1:2026-12-03", NowKind.ILLNESS_CHECK_IN, "How are you feeling today?", priority = 60, module = Module.SYMPTOMS,
            action = NowAction("Check in", NowAction.ILLNESS_CHECK_IN, mapOf("episodeId" to "i1")),
        )
        assertEquals(IllnessText.CHECK_IN_ROUTE, TodayRows.route(item, setOf(Module.SYMPTOMS), "2026-12-03"))
        assertEquals(listOf(item), TodayRows.logNow(listOf(item)))
    }

    @Test
    fun `the + offers Feeling ill with Symptoms and its field on`() {
        assertTrue(QuickAction.ILL in TodayLayout.quickActions(setOf(Module.SYMPTOMS)))
        assertFalse(QuickAction.ILL in TodayLayout.quickActions(setOf(Module.SYMPTOMS), illness = false))
        assertFalse(QuickAction.ILL in TodayLayout.quickActions(setOf(Module.MIND)))
    }

    @Test
    fun `Care's Symptoms card shows an illness going on, with Check in until it's done`() {
        val zone = ZoneId.of("America/New_York")
        val today = LocalDate.of(2026, 12, 3)
        fun ctx(readOnly: Boolean = false, fields: Set<String> = Fields.DEFAULTS) =
            CareContext(0, zone, today, setOf(Module.SYMPTOMS), fields, readOnly = readOnly, clock = { "" })
        assertTrue(CarePart.ILLNESS in CareParts.needed(ctx()))
        assertFalse(CarePart.ILLNESS in CareParts.needed(ctx(fields = Fields.DEFAULTS - Fields.SYMPTOMS_ILLNESS)))

        val card = CareCards.card(CareArea.SYMPTOMS, CareData(illness = IllnessOverview(open = view())), ctx())
        assertEquals("Feeling ill · day 3", card.now?.title)
        assertEquals("most like a cold · easing", card.now?.detail)
        assertEquals(CareActionKind.START, card.now?.action?.kind)
        assertEquals("Check in", card.now?.action?.label)
        assertEquals(IllnessText.CHECK_IN_ROUTE, card.now?.action?.route)

        val done = CareCards.card(CareArea.SYMPTOMS, CareData(illness = IllnessOverview(open = view { it.copy(checkedInToday = true) })), ctx())
        assertEquals("Open", done.now?.action?.label)
        assertEquals(IllnessText.ROUTE, done.now?.action?.route)

        val viewing = CareCards.card(CareArea.SYMPTOMS, CareData(illness = IllnessOverview(open = view())), ctx(readOnly = true))
        assertEquals("Feeling ill · day 3", viewing.now?.title)
        assertNull(viewing.now?.action)

        val over = CareCards.card(CareArea.SYMPTOMS, CareData(illness = IllnessOverview(open = view { it.copy(episode = it.episode.copy(end = 9)) })), ctx())
        assertNull(over.now)
    }
}
