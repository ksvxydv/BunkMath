package io.github.ksvxydv.bunkmath.scan

import io.github.ksvxydv.bunkmath.domain.model.ComponentType
import io.github.ksvxydv.bunkmath.domain.scan.AiTimetableColumn
import io.github.ksvxydv.bunkmath.domain.scan.AiTimetablePayload
import io.github.ksvxydv.bunkmath.domain.scan.AiTimetableSlot
import io.github.ksvxydv.bunkmath.domain.scan.Confidence
import io.github.ksvxydv.bunkmath.domain.scan.ScanFlag
import io.github.ksvxydv.bunkmath.domain.scan.engine.AiTimetableValidator
import io.github.ksvxydv.bunkmath.domain.scan.engine.DeterministicTimetableParser
import io.github.ksvxydv.bunkmath.domain.scan.geometry.GeoWord
import io.github.ksvxydv.bunkmath.domain.scan.geometry.PageGeometry
import io.github.ksvxydv.bunkmath.domain.scan.image.SectionColumnTableDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for **Day-Blocks × Section-Columns** timetables modeled on the NIT Bhopal layout
 * (`Days | Period | Time | Section A..E` with vertically stacked day letters, Lecture Hall
 * sub-headers, repeated 12h Time columns, horizontal `LUNCH BREAK`, merged labs, and cross-section
 * merged banners) plus multi-section [AiTimetableValidator] handling.
 */
class SectionColumnTableDetectorTest {

    private val timeLabels = listOf(
        "9:00-9:55",
        "10:00-10:55",
        "11:00-11:55",
        "12:00-12:55",
        "1:00-2:30",
        "2:30-3:25",
        "3:30-4:25",
        "4:30-5:25",
    )

    private val periodLabels = listOf("I", "II", "III", "IV", "", "V", "VI", "VII")

    // Section column X centers: A=260, B=380, C=500, D=620, E=740
    private val sectionXs = mapOf(
        "A" to 260.0,
        "B" to 380.0,
        "C" to 500.0,
        "D" to 620.0,
        "E" to 740.0,
    )

    private fun wordCentered(text: String, cx: Double, y: Double, width: Double = 60.0, h: Double = 10.0): GeoWord =
        GeoWord(text = text, x0 = cx - width / 2.0, y0 = y, x1 = cx + width / 2.0, y1 = y + h)

    private fun addVerticalDayLetters(out: MutableList<GeoWord>, tokens: List<String>, startY: Double, endY: Double) {
        val step = (endY - startY) / tokens.size.toDouble()
        tokens.forEachIndexed { idx, tok ->
            out.add(wordCentered(tok, cx = 30.0, y = startY + idx * step, width = 18.0, h = 9.0))
        }
    }

    private fun buildNitBhopalFixturePage(): PageGeometry {
        val words = mutableListOf<GeoWord>()

        // Top header row (y = 20..32)
        words.add(wordCentered("Days", 30.0, 20.0, 28.0))
        words.add(wordCentered("Period", 75.0, 20.0, 34.0))
        words.add(wordCentered("Time", 145.0, 20.0, 30.0))
        for ((code, cx) in sectionXs) {
            words.add(wordCentered("Section", cx - 18.0, 20.0, 36.0))
            words.add(wordCentered(code, cx + 10.0, 20.0, 12.0))
        }

        // Room sub-header row (y = 36..46)
        val rooms = mapOf(
            "A" to "Lecture Hall-1",
            "B" to "Lecture Hall-1",
            "C" to "Lecture Hall-2",
            "D" to "Lecture Hall-2",
            "E" to "Lecture Hall-3",
        )
        for ((code, room) in rooms) {
            val parts = room.split(" ")
            val cx = sectionXs[code]!!
            words.add(wordCentered(parts[0], cx - 18.0, 36.0, 38.0))
            words.add(wordCentered(parts[1], cx + 20.0, 36.0, 32.0))
        }

        val dayDefinitions = listOf(
            listOf("M", "O", "N", "D", "A", "Y"),
            listOf("T", "U", "E", "S", "D", "A", "Y"),
            listOf("W", "E", "D", "N", "E", "S", "DAY"),
            listOf("T", "H", "U", "R", "S", "D", "A", "Y"),
            listOf("F", "R", "I", "D", "A", "Y"),
        )

        val rowPitch = 15.0
        val blockGap = 16.0
        var cursorY = 58.0

        val blockStarts = mutableListOf<Double>()
        for ((dayIdx, letters) in dayDefinitions.withIndex()) {
            val blockStartY = cursorY
            blockStarts.add(blockStartY)
            for (r in timeLabels.indices) {
                val ry = cursorY + r * rowPitch
                if (periodLabels[r].isNotEmpty()) {
                    words.add(wordCentered(periodLabels[r], 75.0, ry, 20.0))
                }
                words.add(wordCentered(timeLabels[r], 145.0, ry, 54.0))
                if (r == 4) {
                    // Horizontal LUNCH BREAK banner
                    words.add(wordCentered("LUNCH", 480.0, ry, 40.0))
                    words.add(wordCentered("BREAK", 525.0, ry, 40.0))
                }
            }
            addVerticalDayLetters(words, letters, startY = blockStartY, endY = blockStartY + 8 * rowPitch)

            // Add representative cells for each day (including exact NIT Bhopal edge cases)
            fun cell(row: Int, sec: String, text: String) {
                val y = blockStartY + row * rowPitch
                val cx = sectionXs[sec]!!
                val tokens = text.split(" ")
                if (tokens.size == 1) {
                    words.add(wordCentered(tokens[0], cx, y, 70.0))
                } else {
                    val startX = cx - (tokens.size * 18.0) / 2.0
                    tokens.forEachIndexed { i, tok ->
                        words.add(wordCentered(tok, startX + i * 24.0, y, 22.0))
                    }
                }
            }

            when (dayIdx) {
                0 -> { // MONDAY
                    // Section A: CP-Lab (2-period merge), Engg.Mech., Physics, Maths 1
                    cell(0, "A", "CP-Lab")
                    cell(1, "A", "CP-Lab")
                    cell(5, "A", "Engg.Mech.")
                    cell(6, "A", "Physics")
                    cell(7, "A", "Maths 1")
                    // Section B
                    cell(0, "B", "Maths 1")
                    cell(1, "B", "Physics")
                    // Section C: Phy.Lab-I/EML-II (2-period), Language Lab-I (2-period), Phy.Lab-II/EML-I (2-period)
                    cell(0, "C", "Phy.Lab-I/EML-II")
                    cell(1, "C", "Phy.Lab-I/EML-II")
                    cell(2, "C", "Language Lab-I")
                    cell(3, "C", "Language Lab-I")
                    cell(5, "C", "Phy.Lab-II/EML-I")
                    cell(6, "C", "Phy.Lab-II/EML-I")
                    // Section D & E
                    cell(0, "D", "Maths 1")
                    cell(6, "E", "Maths 1")
                }
                1 -> { // TUESDAY
                    cell(0, "A", "Phy.Lab-I/EML-II")
                    cell(1, "A", "Phy.Lab-I/EML-II")
                    cell(2, "A", "Maths 1")
                    cell(3, "A", "Physics")
                    // Space variation inside consecutive lab: "Phy.Lab-II/ EML-I" vs "Phy.Lab-II/EML-I"
                    cell(5, "A", "Phy.Lab-II/ EML-I")
                    cell(6, "A", "Phy.Lab-II/EML-I")
                    cell(7, "A", "Engg.Mech.")
                    // Section C
                    cell(0, "C", "CP-Lab")
                    cell(1, "C", "CP-Lab")
                    cell(2, "C", "Physics")
                    cell(3, "C", "Maths 1")
                    // Cross-section merged banner: 3:30-5:30PM; PHE for Section C,D & E
                    val bannerY = blockStartY + 6 * rowPitch + 4.0
                    words.add(wordCentered("3:30-5:30PM;", 505.0, bannerY, 68.0))
                    words.add(wordCentered("PHE", 552.0, bannerY, 24.0))
                    words.add(wordCentered("for", 574.0, bannerY, 18.0))
                    words.add(wordCentered("Section", 604.0, bannerY, 38.0))
                    words.add(wordCentered("C,D", 635.0, bannerY, 22.0))
                    words.add(wordCentered("&", 652.0, bannerY, 10.0))
                    words.add(wordCentered("E", 664.0, bannerY, 10.0))
                }
                2 -> { // WEDNESDAY
                    cell(0, "A", "Physics")
                    cell(1, "A", "Engg.Mech.")
                    cell(2, "A", "Language Lab-I")
                    cell(3, "A", "Language Lab-I")
                    cell(0, "C", "Physics")
                    cell(1, "C", "Engg.Mech.")
                    cell(6, "C", "Maths 1")
                }
                3 -> { // THURSDAY
                    cell(0, "A", "Com.Prog.")
                    cell(1, "A", "Maths 1")
                    // Cross-section merged banner: 3:30-5:30PM; PHE for Section A & B
                    val bannerY = blockStartY + 6 * rowPitch + 4.0
                    words.add(wordCentered("3:30-5:30PM;", 260.0, bannerY, 68.0))
                    words.add(wordCentered("PHE", 307.0, bannerY, 24.0))
                    words.add(wordCentered("for", 328.0, bannerY, 18.0))
                    words.add(wordCentered("Section", 358.0, bannerY, 38.0))
                    words.add(wordCentered("A", 384.0, bannerY, 10.0))
                    words.add(wordCentered("&", 396.0, bannerY, 10.0))
                    words.add(wordCentered("B", 408.0, bannerY, 10.0))
                    cell(5, "C", "Physics")
                    cell(6, "C", "Maths 1")
                    cell(7, "C", "Comp. Prog")
                }
                4 -> { // FRIDAY
                    cell(0, "C", "Maths 1")
                    cell(1, "C", "Engg.Mech.")
                    cell(1, "A", "Engg.Graphic(L)")
                    cell(2, "A", "Engg. Graphic")
                    cell(3, "A", "Engg. Graphic")
                    // Banner for Sections A to E
                    val lsmY = blockStartY + 5 * rowPitch
                    words.add(wordCentered("2:30-4:30PM;", 370.0, lsmY, 68.0))
                    words.add(wordCentered("LSM/(B.Tech.", 436.0, lsmY, 62.0))
                    words.add(wordCentered("Sections", 488.0, lsmY, 42.0))
                    words.add(wordCentered("A", 516.0, lsmY, 10.0))
                    words.add(wordCentered("to", 528.0, lsmY, 12.0))
                    words.add(wordCentered("E", 540.0, lsmY, 10.0))
                    words.add(wordCentered("and", 558.0, lsmY, 20.0))
                    words.add(wordCentered("B.Arch.", 586.0, lsmY, 34.0))
                    words.add(wordCentered("students)", 624.0, lsmY, 42.0))
                    // Unrelated B.Arch-only banner (must NOT leak to Section A..E!)
                    val bArchY = blockStartY + 6 * rowPitch
                    words.add(wordCentered("3:30-5:30PM;", 420.0, bArchY, 68.0))
                    words.add(wordCentered("PHE", 466.0, bArchY, 24.0))
                    words.add(wordCentered("(B.Arch.", 498.0, bArchY, 36.0))
                    words.add(wordCentered("students)", 538.0, bArchY, 42.0))
                }
            }

            cursorY += 8 * rowPitch + blockGap
        }

        return PageGeometry(
            pageNumber = 1,
            width = 820.0,
            height = cursorY + 20.0,
            words = words,
            segments = emptyList(),
        )
    }

    @Test
    fun nitBhopalLayout_detectedAndParsedCleanlyForSectionA() {
        val page = buildNitBhopalFixturePage()
        assertTrue(SectionColumnTableDetector.isSectionColumnLayout(page))

        val charts = DeterministicTimetableParser.parseCharts(
            pages = listOf(page),
            selectedSection = "Section A",
        )
        assertEquals(1, charts.size)
        val chart = charts.single()

        assertEquals(
            listOf("Section A", "Section B", "Section C", "Section D", "Section E"),
            chart.scanResult.sections.map { it.label },
        )
        assertFalse(chart.scanResult.metadata.isSingleSection)

        val slots = chart.scanResult.slots
        assertTrue("All filtered slots must belong strictly to Section A", slots.all { it.section == "Section A" })
        assertTrue("No lunch break rows should be emitted as classes", slots.none { it.subjectName.contains("LUNCH", ignoreCase = true) })

        // Monday CP-Lab 2-period merge (09:00-10:55, LAB, Lecture Hall-1)
        val monCpLab = slots.single { it.dayOfWeek == 1 && it.subjectName == "CP-Lab" }
        assertEquals("09:00", monCpLab.startTime)
        assertEquals("10:55", monCpLab.endTime)
        assertEquals(ComponentType.LAB, monCpLab.componentType)
        assertEquals("Lecture Hall-1", monCpLab.room)

        // Monday 12h rollover afternoon slots
        val monMech = slots.single { it.dayOfWeek == 1 && it.subjectName == "Engg.Mech." }
        assertEquals("14:30", monMech.startTime)
        assertEquals("15:25", monMech.endTime)
        val monMaths = slots.single { it.dayOfWeek == 1 && it.subjectName == "Maths 1" }
        assertEquals("16:30", monMaths.startTime)
        assertEquals("17:25", monMaths.endTime)

        // Tuesday space-variant consecutive lab merge ("Phy.Lab-II/ EML-I" + "Phy.Lab-II/EML-I")
        val tueLab2 = slots.single { it.dayOfWeek == 2 && it.subjectName.contains("EML-I") && !it.subjectName.contains("EML-II") }
        assertEquals("14:30", tueLab2.startTime)
        assertEquals("16:25", tueLab2.endTime)
        assertEquals(ComponentType.LAB, tueLab2.componentType)

        // Tuesday PHE banner is ONLY for C, D & E — must NOT leak into Section A!
        assertTrue("Tuesday PHE banner must not leak into Section A", slots.none { it.dayOfWeek == 2 && it.subjectName == "PHE" })

        // Thursday PHE banner for Section A & B (15:30-17:30)
        val thuPhe = slots.single { it.dayOfWeek == 4 && it.subjectName == "PHE" }
        assertEquals("15:30", thuPhe.startTime)
        assertEquals("17:30", thuPhe.endTime)

        // Friday LSM banner for Sections A to E (14:30-16:30)
        val friLsm = slots.single { it.dayOfWeek == 5 && it.subjectName == "LSM" }
        assertEquals("14:30", friLsm.startTime)
        assertEquals("16:30", friLsm.endTime)

        // Friday B.Arch-only PHE banner must NOT leak into Section A!
        assertTrue("Friday B.Arch PHE must not leak into Section A", slots.none { it.dayOfWeek == 5 && it.subjectName == "PHE" })

        // Every emitted slot stays capped at AMBER for safe user review
        assertTrue(slots.all { it.confidence == Confidence.AMBER })
    }

    @Test
    fun nitBhopalLayout_parsedCleanlyForSectionC() {
        val page = buildNitBhopalFixturePage()
        val charts = DeterministicTimetableParser.parseCharts(
            pages = listOf(page),
            selectedSection = "Section C",
        )
        assertEquals(1, charts.size)
        val slots = charts.single().scanResult.slots

        assertTrue("All filtered slots must belong strictly to Section C", slots.all { it.section == "Section C" })

        // Sub-header room for Section C is Lecture Hall-2
        val monPhyLab1 = slots.single { it.dayOfWeek == 1 && it.subjectName == "Phy.Lab-I/EML-II" }
        assertEquals("09:00", monPhyLab1.startTime)
        assertEquals("10:55", monPhyLab1.endTime)
        assertEquals(ComponentType.LAB, monPhyLab1.componentType)
        assertEquals("Lecture Hall-2", monPhyLab1.room)

        // Tuesday CP-Lab merged 09:00-10:55
        val tueCpLab = slots.single { it.dayOfWeek == 2 && it.subjectName == "CP-Lab" }
        assertEquals("09:00", tueCpLab.startTime)
        assertEquals("10:55", tueCpLab.endTime)
        assertEquals(ComponentType.LAB, tueCpLab.componentType)

        // Tuesday PHE banner for Section C, D & E (15:30-17:30)
        val tuePhe = slots.single { it.dayOfWeek == 2 && it.subjectName == "PHE" }
        assertEquals("15:30", tuePhe.startTime)
        assertEquals("17:30", tuePhe.endTime)

        // Thursday PHE banner is ONLY for A & B — must NOT leak into Section C!
        assertTrue("Thursday PHE banner must not leak into Section C", slots.none { it.dayOfWeek == 4 && it.subjectName == "PHE" })

        // Friday LSM banner attributed to Section C (14:30-16:30)
        val friLsm = slots.single { it.dayOfWeek == 5 && it.subjectName == "LSM" }
        assertEquals("14:30", friLsm.startTime)
        assertEquals("16:30", friLsm.endTime)

        // Wednesday vertically stacked W/E/D/N/E/S/DAY reconstructed correctly
        assertTrue(slots.any { it.dayOfWeek == 3 && it.subjectName == "Physics" })
        assertTrue(slots.any { it.dayOfWeek == 3 && it.subjectName == "Engg.Mech." })
    }

    @Test
    fun aiTimetableValidator_multiSectionDoesNotFlagCrossSectionOverlapsAsRed() {
        val payload = AiTimetablePayload(
            title = "NIT Bhopal 1st Year",
            sections = listOf("Section A", "Section B", "Section C"),
            columns = listOf(
                AiTimetableColumn(540, 595, isLunch = false),
                AiTimetableColumn(780, 870, isLunch = true),
            ),
            subjects = emptyList(),
            faculty = emptyList(),
            slots = listOf(
                AiTimetableSlot(
                    dayOfWeek = 1,
                    startMinutes = 540,
                    endMinutes = 655,
                    subjectName = "CP-Lab",
                    componentTypeRaw = "LAB",
                    room = "Lecture Hall-1",
                    section = "Section A",
                    rawText = "CP-Lab",
                    confidenceHint = "HIGH",
                ),
                AiTimetableSlot(
                    dayOfWeek = 1,
                    startMinutes = 540,
                    endMinutes = 595,
                    subjectName = "Maths 1",
                    componentTypeRaw = "LECTURE",
                    room = "Lecture Hall-1",
                    section = "Section B",
                    rawText = "Maths 1",
                    confidenceHint = "HIGH",
                ),
                AiTimetableSlot(
                    dayOfWeek = 2,
                    startMinutes = 930,
                    endMinutes = 1050,
                    subjectName = "PHE",
                    componentTypeRaw = "LECTURE",
                    section = "Section C",
                    rawText = "3:30-5:30PM; PHE for Section C,D & E",
                    confidenceHint = "HIGH",
                ),
            ),
        )

        val result = AiTimetableValidator.validate(payload, degraded = false)
        assertFalse(result.metadata.isSingleSection)
        assertEquals(listOf("Section A", "Section B", "Section C"), result.sections.map { it.label })
        assertEquals(3, result.slots.size)
        // Cross-section parallel slots at Mon 09:00 must remain AMBER (never falsely flagged TIME_OVERLAP/RED).
        assertTrue(result.slots.all { it.confidence == Confidence.AMBER })
        assertTrue(result.slots.none { ScanFlag.TIME_OVERLAP in it.flags })
    }
}
