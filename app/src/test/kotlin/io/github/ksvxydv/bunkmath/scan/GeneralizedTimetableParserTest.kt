package io.github.ksvxydv.bunkmath.scan

import io.github.ksvxydv.bunkmath.domain.model.ComponentType
import io.github.ksvxydv.bunkmath.domain.scan.CellEntry
import io.github.ksvxydv.bunkmath.domain.scan.CellGrid
import io.github.ksvxydv.bunkmath.domain.scan.ColumnKind
import io.github.ksvxydv.bunkmath.domain.scan.ColumnModel
import io.github.ksvxydv.bunkmath.domain.scan.Confidence
import io.github.ksvxydv.bunkmath.domain.scan.DayRow
import io.github.ksvxydv.bunkmath.domain.scan.ImportedSlotDraft
import io.github.ksvxydv.bunkmath.domain.scan.ReviewAnalyzer
import io.github.ksvxydv.bunkmath.domain.scan.ScanFlag
import io.github.ksvxydv.bunkmath.domain.scan.ScanWarning
import io.github.ksvxydv.bunkmath.domain.scan.engine.CellBlockParser
import io.github.ksvxydv.bunkmath.domain.scan.engine.DeterministicTimetableParser
import io.github.ksvxydv.bunkmath.domain.scan.engine.HeaderTimeParser
import io.github.ksvxydv.bunkmath.domain.scan.engine.LegendParser
import io.github.ksvxydv.bunkmath.domain.scan.engine.LegendRegion
import io.github.ksvxydv.bunkmath.domain.scan.engine.ParsedLegend
import io.github.ksvxydv.bunkmath.domain.scan.engine.RawCellDraft
import io.github.ksvxydv.bunkmath.domain.scan.geometry.GeoSegment
import io.github.ksvxydv.bunkmath.domain.scan.geometry.GeoWord
import io.github.ksvxydv.bunkmath.domain.scan.geometry.PageGeometry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests covering generalized timetable parsing across:
 * 1. Single-section Word-exported PDFs with segmented borders, unlabeled vertical Lunch Break column,
 *    merged multi-column lab cells, asterisk course codes (`CSN12401*(L)` / `CSN12401*(P)`),
 *    facility/lab names (`CCSF LAB`) that must NOT become sections, and irregular legends.
 * 2. Malformed course-code typos (`ECN13104L()`, `EEN13101(L GS7 )`, `CSN12401#(T)`).
 * 3. Generic non-MNNIT layouts: transposed days-as-columns via [DeterministicTimetableParser],
 *    12h AM/PM & implicit afternoon rollover, dot/`to` separators, 50-min slots, Tea breaks,
 *    and plain subject names without course codes or legends.
 * 4. [ReviewAnalyzer.evaluateParseHealth] confidence scoring and AI Vision escalation triggers.
 */
class GeneralizedTimetableParserTest {

    @Test
    fun ecmStyleSingleSection_segmentedBordersUnlabeledLunchMergedLabAsteriskCodesIrregularLegend() {
        // Vertical grid edges matching real 2nd-sem ECM layout (x=462..481 is unlabeled Lunch Break)
        val colXs = listOf(54.0, 120.0, 177.0, 250.0, 322.0, 395.0, 462.0, 481.0, 547.0, 623.0, 691.0, 766.0)
        // Row bands: header, Mon, Tue, Wed, Thu, Fri (Mon-Fri only, no Saturday)
        val rowYs = listOf(109.0, 133.5, 161.0, 194.5, 223.0, 248.0, 275.0)

        val segments = mutableListOf<GeoSegment>()
        // Per-row vertical segments with 0.4pt gaps (Word/LibreOffice export pattern)
        for (r in 0 until rowYs.size - 1) {
            val y0 = rowYs[r] + 0.2
            val y1 = rowYs[r + 1] - 0.2
            for (x in colXs) {
                // Omit divider between 14:00-15:00 and 15:00-16:00 on Tuesday (merged 2h lab cell!)
                if (r == 2 && x == 547.0) continue
                segments.add(GeoSegment(x, y0, x, y1))
            }
        }
        // Horizontal rules break cleanly around the Lunch Break column (462..481)
        for (y in rowYs) {
            if (y == 109.0) {
                segments.add(GeoSegment(54.0, y, 766.0, y))
            } else {
                segments.add(GeoSegment(54.0, y, 462.0, y))
                segments.add(GeoSegment(481.0, y, 766.0, y))
            }
        }

        val words = listOf(
            // Header title with single-section label only in document title
            GeoWord("Second", 300.0, 88.0, 350.0, 102.0),
            GeoWord("Semester", 355.0, 88.0, 415.0, 102.0),
            GeoWord("(Section", 420.0, 88.0, 470.0, 102.0),
            GeoWord("O)", 474.0, 88.0, 490.0, 102.0),
            // Time headers (gap over 462..481: 12:00-13:00 jumps straight to 14:00 15:00)
            GeoWord("08:00-09:00", 125.0, 112.0, 172.0, 122.0),
            GeoWord("Hrs.", 125.0, 123.0, 145.0, 132.0),
            GeoWord("09:00-10:00", 182.0, 112.0, 230.0, 122.0),
            GeoWord("Hrs.", 182.0, 123.0, 202.0, 132.0),
            GeoWord("10:00-11:00", 255.0, 112.0, 302.0, 122.0),
            GeoWord("Hrs.", 255.0, 123.0, 275.0, 132.0),
            GeoWord("11:00-12:00", 327.0, 112.0, 374.0, 122.0),
            GeoWord("Hrs.", 327.0, 123.0, 347.0, 132.0),
            GeoWord("12:00-13:00", 400.0, 112.0, 446.0, 122.0),
            GeoWord("Hrs.", 400.0, 123.0, 420.0, 132.0),
            GeoWord("14:00", 486.0, 112.0, 508.0, 122.0),
            GeoWord("15:00", 517.0, 112.0, 539.0, 122.0),
            GeoWord("Hrs.", 486.0, 123.0, 506.0, 132.0),
            GeoWord("15:00-16:00", 552.0, 112.0, 598.0, 122.0),
            GeoWord("Hrs.", 600.0, 112.0, 617.0, 122.0),
            GeoWord("16:00", 628.0, 112.0, 650.0, 122.0),
            GeoWord("-17:00", 652.0, 112.0, 676.0, 122.0),
            GeoWord("Hrs.", 628.0, 123.0, 648.0, 132.0),
            GeoWord("17:00", 696.0, 112.0, 718.0, 122.0),
            GeoWord("-18:00", 720.0, 112.0, 745.0, 122.0),
            GeoWord("Hrs.", 696.0, 123.0, 716.0, 132.0),

            // Vertical Lunch Break words inside narrow x=462..481 column
            GeoWord("Break", 467.0, 166.0, 479.0, 190.0),
            GeoWord("Lunch", 467.0, 192.0, 479.0, 218.0),

            // Monday (08:00-09:00 empty!)
            GeoWord("Monday", 59.0, 140.0, 91.0, 152.0),
            GeoWord("PHN12501(P)", 187.0, 140.0, 240.0, 150.0),
            GeoWord("PHN12501(P)", 260.0, 140.0, 312.0, 150.0),
            GeoWord("CSN12601(P)", 327.0, 136.0, 380.0, 146.0),
            GeoWord("CCSF", 327.0, 148.0, 350.0, 158.0),
            GeoWord("LAB", 353.0, 148.0, 370.0, 158.0),
            GeoWord("CSN12601(P)", 400.0, 136.0, 452.0, 146.0),
            GeoWord("CCSF", 407.0, 148.0, 430.0, 158.0),
            GeoWord("LAB", 433.0, 148.0, 450.0, 158.0),
            GeoWord("CSN12401*(L)", 486.0, 136.0, 542.0, 146.0),
            GeoWord("NLH1", 486.0, 148.0, 508.0, 158.0),
            GeoWord("EAN12700(L)", 552.0, 136.0, 603.0, 146.0),
            GeoWord("GS4", 552.0, 148.0, 569.0, 158.0),

            // Tuesday (horizontally merged 2h cell: CSN12401*(P) CCTF LAB spanning 481..623)
            GeoWord("Tuesday", 59.0, 168.0, 93.0, 180.0),
            GeoWord("MAN12108(L)", 327.0, 164.0, 380.0, 174.0),
            GeoWord("FW4", 349.0, 176.0, 367.0, 186.0),
            GeoWord("AMN12102(L)", 400.0, 164.0, 453.0, 174.0),
            GeoWord("GS5", 400.0, 176.0, 417.0, 186.0),
            GeoWord("CSN12401*(P)", 497.0, 170.0, 558.0, 182.0),
            GeoWord("CCTF", 561.0, 170.0, 585.0, 182.0),
            GeoWord("LAB", 588.0, 170.0, 607.0, 182.0),
            GeoWord("PHN12501(T)", 628.0, 164.0, 680.0, 174.0),
            GeoWord("FW4", 628.0, 176.0, 646.0, 186.0),

            // Wednesday
            GeoWord("Wednesday", 59.0, 200.0, 106.0, 212.0),
            GeoWord("EAN12700(L)", 327.0, 198.0, 379.0, 208.0),
            GeoWord("GS3", 327.0, 210.0, 344.0, 220.0),
            GeoWord("AMN12102(L)", 400.0, 198.0, 453.0, 208.0),
            GeoWord("GS3", 400.0, 210.0, 417.0, 220.0),
            GeoWord("CSN12401*(L)", 486.0, 198.0, 542.0, 208.0),
            GeoWord("NLH1", 486.0, 210.0, 508.0, 220.0),
            GeoWord("MEN12601(L)", 552.0, 198.0, 605.0, 208.0),
            GeoWord("GW4", 552.0, 210.0, 571.0, 220.0),
            GeoWord("MAN12108(L)", 628.0, 198.0, 681.0, 208.0),
            GeoWord("GW4", 628.0, 210.0, 647.0, 220.0),
            GeoWord("IDN12600(L)", 696.0, 198.0, 745.0, 208.0),
            GeoWord("NLH2", 698.0, 210.0, 721.0, 220.0),

            // Thursday
            GeoWord("Thursday", 59.0, 228.0, 97.0, 240.0),
            GeoWord("CSN12601(L)", 182.0, 226.0, 234.0, 236.0),
            GeoWord("GS3", 182.0, 238.0, 199.0, 246.0),
            GeoWord("CSN12601(L)", 255.0, 226.0, 307.0, 236.0),
            GeoWord("GS3", 255.0, 238.0, 272.0, 246.0),
            GeoWord("PHN12501(L)", 327.0, 226.0, 379.0, 236.0),
            GeoWord("GW4", 327.0, 238.0, 347.0, 246.0),
            GeoWord("MAN12108(L)", 400.0, 226.0, 453.0, 236.0),
            GeoWord("GW4", 400.0, 238.0, 419.0, 246.0),
            GeoWord("MEN12601(P)", 486.0, 228.0, 540.0, 240.0),
            GeoWord("MEN12601(P)", 552.0, 228.0, 606.0, 240.0),

            // Friday
            GeoWord("Friday", 59.0, 254.0, 85.0, 266.0),
            GeoWord("IDN12600(L)", 255.0, 252.0, 304.0, 262.0),
            GeoWord("NLH1", 257.0, 264.0, 279.0, 274.0),
            GeoWord("PHN12501(L)", 327.0, 252.0, 379.0, 262.0),
            GeoWord("GW4", 327.0, 264.0, 347.0, 274.0),
            GeoWord("AMN12102(L)", 486.0, 252.0, 539.0, 262.0),
            GeoWord("FN4", 486.0, 264.0, 502.0, 274.0),
            GeoWord("MAN12108(T)", 552.0, 252.0, 605.0, 262.0),
            GeoWord("GW4", 552.0, 264.0, 571.0, 274.0),
            GeoWord("CSN12401*(L)", 696.0, 252.0, 752.0, 262.0),
            GeoWord("NLH2", 696.0, 264.0, 718.0, 274.0),

            // Irregular legend (extra '=', '-', unclosed '(2L', asterisk code)
            GeoWord("PHN12501=", 92.0, 287.0, 139.0, 298.0),
            GeoWord("Engineering", 141.0, 287.0, 186.0, 298.0),
            GeoWord("Physics-I(2L,1T,2P)", 189.0, 287.0, 268.0, 298.0),
            GeoWord("MAN12108-Mathematics-II", 92.0, 300.0, 198.0, 311.0),
            GeoWord("(3L,1T)", 200.0, 300.0, 232.0, 311.0),
            GeoWord("CSN12601=", 92.0, 313.0, 145.0, 324.0),
            GeoWord("Intro", 148.0, 313.0, 170.0, 324.0),
            GeoWord("to", 173.0, 313.0, 183.0, 324.0),
            GeoWord("AI", 186.0, 313.0, 196.0, 324.0),
            GeoWord("=(2L,2P)", 200.0, 313.0, 240.0, 324.0),
            GeoWord("AMN12102=", 92.0, 326.0, 142.0, 337.0),
            GeoWord("Fluid", 144.0, 326.0, 163.0, 337.0),
            GeoWord("Mechanics(3L)", 165.0, 326.0, 224.0, 337.0),
            GeoWord("IDN12600=", 92.0, 339.0, 138.0, 350.0),
            GeoWord("Environment", 140.0, 339.0, 196.0, 350.0),
            GeoWord("(2L)", 199.0, 339.0, 218.0, 350.0),
            GeoWord("MEN12601=", 92.0, 352.0, 142.0, 363.0),
            GeoWord("Graphics", 144.0, 352.0, 184.0, 363.0),
            GeoWord("(1L,2P)", 187.0, 352.0, 220.0, 363.0),
            GeoWord("EAN12700=", 92.0, 365.0, 145.0, 376.0),
            GeoWord("Professional", 147.0, 365.0, 194.0, 376.0),
            GeoWord("Ethics", 196.0, 365.0, 220.0, 376.0),
            GeoWord("=", 223.0, 365.0, 229.0, 376.0),
            GeoWord("(2L", 232.0, 365.0, 248.0, 376.0),
            GeoWord("CSN12401*", 92.0, 378.0, 139.0, 389.0),
            GeoWord("=Data", 141.0, 378.0, 165.0, 389.0),
            GeoWord("Structure", 168.0, 378.0, 205.0, 389.0),
            GeoWord("=", 207.0, 378.0, 213.0, 389.0),
            GeoWord("(2L,2P)", 215.0, 378.0, 250.0, 389.0),
        )

        val page = PageGeometry(pageNumber = 1, width = 792.0, height = 612.0, words = words, segments = segments)
        val charts = DeterministicTimetableParser.parseCharts(listOf(page))
        assertEquals("Should detect exactly 1 chart", 1, charts.size)
        val chart = charts.single()

        // Segmented vertical borders must be stitched (NO ruleless fallback!)
        assertFalse("Must detect stitched vertical ruling lines", chart.usedRulelessFallback)

        // Single-section detection: CCSF LAB / CCTF LAB / GS3 / NLH1 must NEVER be mistaken for sections!
        assertTrue("Must be classified as single-section, got sections=${chart.vocabulary.sections}", chart.vocabulary.isSingleSection)
        assertTrue("Sections must be empty when only rooms/labs appear in cells, got ${chart.vocabulary.sections}", chart.vocabulary.sections.isEmpty())

        // Unlabeled Lunch Break column detected accurately at 13:00-14:00 without shifting afternoon slots!
        val lunchCol = chart.columns.single { it.kind == ColumnKind.LUNCH }
        assertEquals("13:00", lunchCol.startTime)
        assertEquals("14:00", lunchCol.endTime)

        // Afternoon slots stay at exact times (14:00, 15:00, 16:00, 17:00)
        val wedLast = chart.scanResult.slots.single { it.dayOfWeek == 3 && it.subjectCode == "IDN12600" }
        assertEquals("17:00", wedLast.startTime)
        assertEquals("18:00", wedLast.endTime)

        // Merged 2-hour Tuesday lab CSN12401*(P) CCTF LAB
        val tueLab = chart.scanResult.slots.single { it.dayOfWeek == 2 && it.componentType == ComponentType.LAB }
        assertEquals("CSN12401", tueLab.subjectCode)
        assertEquals("Data Structure", tueLab.subjectName)
        assertEquals("14:00", tueLab.startTime)
        assertEquals("16:00", tueLab.endTime)
        assertEquals("CCTF LAB", tueLab.room)

        // CCSF LAB room preserved intact on Monday CSN12601(P)
        val monAiLab = chart.scanResult.slots.single { it.dayOfWeek == 1 && it.subjectCode == "CSN12601" }
        assertEquals("11:00", monAiLab.startTime)
        assertEquals("13:00", monAiLab.endTime)
        assertEquals("CCSF LAB", monAiLab.room)

        // Irregular legend resolved cleanly (including unclosed '(2L', extra '=', '-')
        assertEquals("Data Structure", chart.legend.courses["CSN12401"]?.name)
        assertEquals("Professional Ethics", chart.legend.courses["EAN12700"]?.name)
        assertEquals(2, chart.legend.courses["EAN12700"]?.hoursByType?.get(ComponentType.LECTURE))
        assertEquals("Mathematics-II", chart.legend.courses["MAN12108"]?.name)
        assertEquals("Intro to AI", chart.legend.courses["CSN12601"]?.name)

        // 8 distinct subjects, 23 merged slots (26 blocks: 24 1h + 1 2h merged = 27 total hours)
        assertEquals(8, chart.scanResult.subjects.size)
        assertEquals(23, chart.scanResult.slots.size)
    }

    @Test
    fun cellBlockParser_handlesMalformedTyposAndAsteriskHashMarkers() {
        val draft = RawCellDraft(1, "mon", 1, "mon/col1", 1, 792.0, 612.0, 0.0, 0.0, 100.0, 40.0, emptyList(), 0, emptyList())
        val emptyLegend = LegendParser.parse(emptyList())
        val vocab = CellBlockParser.discoverVocabulary(emptyList(), emptyLegend)

        val (_, s1) = CellBlockParser.splitCellLinesIntoSegments(listOf("ECN13104L() FN1"))
        val p1 = CellBlockParser.parseSegment(s1.single(), draft, "09:00", "10:00", vocab, emptyLegend)!!
        assertEquals("ECN13104", p1.block.courseCode)
        assertEquals(ComponentType.LECTURE, p1.block.componentType)
        assertEquals("FN1", p1.block.room)

        val (_, s2) = CellBlockParser.splitCellLinesIntoSegments(listOf("EEN13101(L GS7 )"))
        val p2 = CellBlockParser.parseSegment(s2.single(), draft, "10:00", "11:00", vocab, emptyLegend)!!
        assertEquals("EEN13101", p2.block.courseCode)
        assertEquals(ComponentType.LECTURE, p2.block.componentType)
        assertEquals("GS7", p2.block.room)

        val (_, s3) = CellBlockParser.splitCellLinesIntoSegments(listOf("CSN12401#(T) GW4"))
        val p3 = CellBlockParser.parseSegment(s3.single(), draft, "11:00", "12:00", vocab, emptyLegend)!!
        assertEquals("CSN12401", p3.block.courseCode)
        assertEquals(ComponentType.TUTORIAL, p3.block.componentType)
        assertEquals("GW4", p3.block.room)
    }

    @Test
    fun genericNonMnnit_transposedGrid12hRolloverDotToSeparatorsTeaBreakAndCodelessNoLegend() {
        // (a) Transposed grid parsed end-to-end via DeterministicTimetableParser.parseCharts
        val transposedPage = PageGeometry(
            pageNumber = 1,
            width = 600.0,
            height = 340.0,
            words = listOf(
                GeoWord("Monday", 120.0, 40.0, 170.0, 52.0),
                GeoWord("Tuesday", 260.0, 40.0, 310.0, 52.0),
                GeoWord("Wednesday", 400.0, 40.0, 465.0, 52.0),
                GeoWord("9:00-9:50", 10.0, 100.0, 80.0, 112.0),
                GeoWord("9:50-10:40", 10.0, 160.0, 80.0, 172.0),
                GeoWord("10:40-11:30", 10.0, 220.0, 80.0, 232.0),
                GeoWord("Data Structures", 110.0, 98.0, 195.0, 110.0),
                GeoWord("Maths Lab", 250.0, 158.0, 315.0, 170.0),
                GeoWord("Operating Systems - Room 204", 395.0, 218.0, 560.0, 230.0),
            ),
            segments = emptyList(),
        )
        val tCharts = DeterministicTimetableParser.parseCharts(listOf(transposedPage))
        assertEquals(1, tCharts.size)
        val tSlots = tCharts.single().scanResult.slots
        assertEquals(3, tSlots.size)
        assertEquals(ComponentType.LECTURE, tSlots.single { it.dayOfWeek == 1 }.componentType)
        assertEquals("Data Structures", tSlots.single { it.dayOfWeek == 1 }.subjectName)
        assertEquals(ComponentType.LAB, tSlots.single { it.dayOfWeek == 2 }.componentType)
        assertEquals("Maths", tSlots.single { it.dayOfWeek == 2 }.subjectName)
        val osSlot = tSlots.single { it.dayOfWeek == 3 }
        assertEquals("Operating Systems", osSlot.subjectName)
        assertEquals("204", osSlot.room)
        assertEquals("10:40", osSlot.startTime)
        assertEquals("11:30", osSlot.endTime)

        // (b) 12h AM/PM, implicit afternoon rollover without AM/PM, dot separators, 'to', Tea break
        val mixedHeaders = listOf(
            1 to "8.30-9.20",
            2 to "9:20 to 10:10 AM",
            3 to "10:10 - 11:00",
            4 to "Tea",
            5 to "11:20-12:10",
            6 to "12:10-1:00",
            7 to "1:00-1:50",
            8 to "1:50-2:40",
        )
        val (resolved, warnings) = HeaderTimeParser.resolveSequence(mixedHeaders, lunchColumnIndices = setOf(4))
        assertTrue("Mixed non-MNNIT headers should resolve cleanly, got $warnings", warnings.isEmpty())
        assertEquals("08:30", resolved[0].startTime)
        assertEquals("09:20", resolved[0].endTime)
        assertEquals("09:20", resolved[1].startTime)
        assertEquals("10:10", resolved[1].endTime)
        assertEquals("11:00", resolved[3].startTime)
        assertEquals("11:20", resolved[3].endTime)
        assertEquals("12:10", resolved[5].startTime)
        assertEquals("13:00", resolved[5].endTime)
        assertEquals("13:00", resolved[6].startTime)
        assertEquals("13:50", resolved[6].endTime)
        assertEquals("13:50", resolved[7].startTime)
        assertEquals("14:40", resolved[7].endTime)

        // (c) Plain subject names with no legend or course codes default type cleanly
        val draft = RawCellDraft(1, "mon", 1, "mon/col1", 1, 600.0, 400.0, 0.0, 0.0, 100.0, 40.0, emptyList(), 0, emptyList())
        val tut = CellBlockParser.parseCodelessCell(listOf("Linear Algebra Tutorial"), draft, "09:00", "10:00", ParsedLegend(emptyMap(), emptyMap()))!!
        assertEquals(ComponentType.TUTORIAL, tut.block.componentType)
        val lec = CellBlockParser.parseCodelessCell(listOf("Operating Systems - Room 204"), draft, "10:00", "11:00", ParsedLegend(emptyMap(), emptyMap()))!!
        assertEquals(ComponentType.LECTURE, lec.block.componentType)
        assertEquals("Operating Systems", lec.block.courseName)
        assertEquals("204", lec.block.room)
    }

    @Test
    fun reviewAnalyzer_parseHealthTriggersAiVisionOnUnparsedOrEmptyOrAmbiguousLayouts() {
        val sampleSlot = ImportedSlotDraft(
            draftId = "s1",
            subjectDraftId = "sub1",
            subjectName = "Algorithms",
            componentType = ComponentType.LECTURE,
            dayOfWeek = 1,
            startTimeMinutes = 540,
            endTimeMinutes = 600,
            roomNumber = "LH1",
            confidence = Confidence.GREEN,
        )

        // Healthy parse
        val healthy = ReviewAnalyzer.evaluateParseHealth(
            slots = listOf(sampleSlot),
            columns = listOf(ColumnModel(1, ColumnKind.SLOT, "09:00", "10:00", 540, 600, 0.0, 100.0, "09-10")),
        )
        assertFalse(healthy.shouldSuggestAiVision)
        assertEquals(1.0f, healthy.score, 1e-4f)

        // Empty slots
        val empty = ReviewAnalyzer.evaluateParseHealth(slots = emptyList())
        assertTrue(empty.shouldSuggestAiVision)
        assertEquals(0f, empty.score, 1e-4f)
        assertNotNull(empty.reason)

        // Mostly unparsed non-empty grid cells
        val unparsedGrid = CellGrid(
            pageCount = 1,
            columns = listOf(ColumnModel(1, ColumnKind.SLOT, "09:00", "10:00", 540, 600, 0.0, 100.0, "09-10")),
            rows = listOf(
                DayRow(
                    dayOfWeek = 1,
                    dayLabel = "mon",
                    page = 1,
                    y0 = 0.0,
                    y1 = 40.0,
                    cells = listOf(
                        CellEntry(1, "mon", 1, "mon/col1", 1, null, "Strange Text 1", listOf("Strange Text 1"), emptyList()),
                        CellEntry(1, "mon", 2, "mon/col2", 1, null, "Strange Text 2", listOf("Strange Text 2"), emptyList()),
                        CellEntry(1, "mon", 3, "mon/col3", 1, null, "Strange Text 3", listOf("Strange Text 3"), emptyList()),
                        CellEntry(1, "mon", 4, "mon/col4", 1, null, "Strange Text 4", listOf("Strange Text 4"), emptyList()),
                    ),
                ),
            ),
        )
        val partial = ReviewAnalyzer.evaluateParseHealth(
            slots = listOf(sampleSlot),
            cellGrid = unparsedGrid,
        )
        assertTrue(partial.shouldSuggestAiVision)
        assertEquals(4, partial.unparsedGridCells)
        assertTrue(partial.score < 0.5f)

        // Ambiguous header warning
        val headerIssue = ReviewAnalyzer.evaluateParseHealth(
            slots = listOf(sampleSlot),
            warnings = listOf(ScanWarning(ScanFlag.HEADER_TIME_ANOMALY, "Unparseable time header", Confidence.AMBER)),
            columns = listOf(ColumnModel(1, ColumnKind.SLOT, "09:00", "10:00", 540, 600, 0.0, 100.0, "???")),
        )
        assertTrue(headerIssue.shouldSuggestAiVision)
        assertTrue(headerIssue.hasHeaderAnomaly)
    }
}
