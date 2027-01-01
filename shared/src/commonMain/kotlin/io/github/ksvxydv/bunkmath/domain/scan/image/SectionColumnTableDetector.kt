package io.github.ksvxydv.bunkmath.domain.scan.image

import io.github.ksvxydv.bunkmath.domain.model.ComponentType
import io.github.ksvxydv.bunkmath.domain.scan.CellGrid
import io.github.ksvxydv.bunkmath.domain.scan.ChartMetadata
import io.github.ksvxydv.bunkmath.domain.scan.ColumnKind
import io.github.ksvxydv.bunkmath.domain.scan.ColumnModel
import io.github.ksvxydv.bunkmath.domain.scan.Confidence
import io.github.ksvxydv.bunkmath.domain.scan.DetectedSection
import io.github.ksvxydv.bunkmath.domain.scan.ParsedSlot
import io.github.ksvxydv.bunkmath.domain.scan.ParsedSubject
import io.github.ksvxydv.bunkmath.domain.scan.Provenance
import io.github.ksvxydv.bunkmath.domain.scan.ScanFlag
import io.github.ksvxydv.bunkmath.domain.scan.ScanResult
import io.github.ksvxydv.bunkmath.domain.scan.ScanWarning
import io.github.ksvxydv.bunkmath.domain.scan.SubjectNameNormalizer
import io.github.ksvxydv.bunkmath.domain.scan.engine.ChartParseResult
import io.github.ksvxydv.bunkmath.domain.scan.engine.DocumentVocabulary
import io.github.ksvxydv.bunkmath.domain.scan.engine.GridBuilder
import io.github.ksvxydv.bunkmath.domain.scan.engine.HeaderTimeParser
import io.github.ksvxydv.bunkmath.domain.scan.engine.ParsedLegend
import io.github.ksvxydv.bunkmath.domain.scan.engine.SectionFilter
import io.github.ksvxydv.bunkmath.domain.scan.geometry.GeoWord
import io.github.ksvxydv.bunkmath.domain.scan.geometry.PageGeometry
import kotlin.math.abs

/**
 * Pure-Kotlin detector and parser for **Day-Blocks × Section-Columns** timetables
 * (e.g., `Days | Period | Time | Section A | Section B | Section C | Section D | Section E`).
 *
 * Handles:
 * - Optional room/hall sub-header row (`Lecture Hall-1`, `Lecture Hall-2`, `LH-1`, etc.).
 * - Vertically stacked single-letter day labels (`M`, `O`, `N`, `D`, `A`, `Y` -> `MONDAY`,
 *   `W`, `E`, `D`, `N`, `E`, `S`, `DAY` -> `WEDNESDAY`) as well as normal horizontal day labels.
 * - Repeated `Time` columns per day block with 12-hour rollover (`1:00-2:30` -> `13:00-14:30`,
 *   `2:30-3:25` -> `14:30-15:25`, `4:30-5:25` -> `16:30-17:25`).
 * - Horizontal `LUNCH BREAK` / `BREAK` / `RECESS` rows skipped cleanly.
 * - Consecutive identical lab rows merged into a single multi-period `LAB` (`P`) slot,
 *   tolerating short passing gaps (up to 10 minutes, e.g., `09:00-09:55` + `10:00-10:55`).
 * - Cross-section merged banners (e.g., `3:30-5:30PM; PHE for Section C,D & E`,
 *   `2:30-4:30PM; LSM/(B.Tech. Sections A to E...)`) attributed cleanly to each listed section.
 *
 * Always caps emitted slots at [Confidence.AMBER] with [ScanFlag.NO_RULING_LINES_FALLBACK] so
 * users review complex layouts before importing.
 */
object SectionColumnTableDetector {

    private val TIME_WORD_REGEX = Regex("""\btime\b|\btimings?\b|\bslot\b""", RegexOption.IGNORE_CASE)
    private val TIME_TOKEN_REGEX = Regex("""\d{1,2}\s*[:.]\s*\d{2}""")
    private val LUNCH_ROW_REGEX = Regex("""\b(?:lunch|recess|tea\s+break|break)\b""", RegexOption.IGNORE_CASE)
    private val SECTION_START_REGEX = Regex("""^(?:section|sec\.?|batch|group|div\.?|branch)$""", RegexOption.IGNORE_CASE)
    private val SECTION_COMBINED_REGEX = Regex(
        """^(?:section|sec\.?|batch|group|div\.?|branch)(?:\s*[-:.]\s*|\s+|(?=[A-Z0-9]$|\d))([A-Za-z0-9]{1,6})$""",
        RegexOption.IGNORE_CASE,
    )
    private val ROOM_SUBHEADER_REGEX = Regex(
        """\b(?:lecture\s*hall|hall|room|rm|lh|nlh|lab|block|aud|auditorium|classroom|seminar)\b""",
        RegexOption.IGNORE_CASE,
    )

    // Cross-section banner matching
    private val BANNER_LEADING_TIME_REGEX = Regex(
        """^\s*(\d{1,2}\s*[:.]\s*\d{2}(?:\s*[AaPp]\.?[Mm]\.?)?\s*[-–—]\s*\d{1,2}\s*[:.]\s*\d{2}(?:\s*[AaPp]\.?[Mm]\.?)?)\s*[;:\-]?\s*(.+)$""",
    )
    private val SECTION_RANGE_REGEX = Regex(
        """\b(?:sections?|sec\.?|batches?|groups?)\s+([A-Za-z0-9]+)\s*(?:to|through|[-–—])\s*([A-Za-z0-9]+)\b""",
        RegexOption.IGNORE_CASE,
    )
    private val SECTION_LIST_REGEX = Regex(
        """\b(?:for\s+)?(?:sections?|sec\.?|batches?|groups?)\s+([A-Za-z0-9]+(?:\s*(?:,|&|and|/)\s*[A-Za-z0-9]+)*)""",
        RegexOption.IGNORE_CASE,
    )
    private val BANNER_SUBJECT_CLEANUP_REGEX = Regex(
        """\s*(?:\bfor\s+(?:sections?|sec\.?|batches?|groups?)\b|/\s*\(|\().*$""",
        RegexOption.IGNORE_CASE,
    )
    private val COMPONENT_LAB_REGEX = Regex("""(?:^|[\s\-./(])(?:lab|laboratory|practical|prac)(?:$|[\s\-./)])""", RegexOption.IGNORE_CASE)
    private val COMPONENT_TUT_REGEX = Regex("""(?:^|[\s\-./(])(?:tutorial|tut)(?:$|[\s\-./)])""", RegexOption.IGNORE_CASE)
    private val COMPONENT_PAREN_REGEX = Regex("""\(\s*([LTP])\s*\)""", RegexOption.IGNORE_CASE)
    private val SLASH_SPACE_REGEX = Regex("""\s*/\s*""")
    private val MULTI_SPACE_REGEX = Regex("""\s+""")

    private const val MAX_CONSECUTIVE_GAP_MINUTES = 10

    private data class SectionColumn(
        val index: Int,
        val label: String,
        val shortCode: String,
        val headerWordX0: Double,
        val headerWordX1: Double,
        val headerCx: Double,
        val x0: Double,
        val x1: Double,
        val room: String = "",
    )

    private data class DetectedHeader(
        val headerY0: Double,
        val headerY1: Double,
        val timeColX0: Double,
        val timeColX1: Double,
        val dayColX1: Double,
        val sections: List<SectionColumn>,
    )

    private data class TimeRowEntry(
        val y0: Double,
        val y1: Double,
        val cy: Double,
        val rawText: String,
        val rawStartHour: Int,
        val startMinutes: Int,
        val endMinutes: Int,
        val isLunch: Boolean = false,
    )

    private data class DayBlock(
        val dayOfWeek: Int,
        val dayLabel: String,
        val y0: Double,
        val y1: Double,
        val rows: List<TimeRowEntry>,
    )

    /**
     * Returns `true` when [page] matches a **Day-Blocks × Section-Columns** timetable layout
     * (top header containing `Time` + 2 or more section columns like `Section A`, `Section B`).
     */
    fun isSectionColumnLayout(page: PageGeometry): Boolean {
        val header = detectHeader(page) ?: return false
        val bodyTimeRows = extractTimeRows(page, header, bodyStartY = header.headerY1)
        return bodyTimeRows.size >= 3
    }

    /**
     * Parses a **Day-Blocks × Section-Columns** [page] into a [ChartParseResult], or returns
     * `null` if [page] does not match this layout.
     */
    fun tryParseChart(
        page: PageGeometry,
        selectedSection: String? = null,
        defaultLabUnits: Int = 1,
    ): ChartParseResult? {
        val header = detectHeader(page) ?: return null
        val (sectionsWithRooms, bodyStartY) = detectRoomSubHeader(page, header)
        val rawTimeRows = extractTimeRows(page, header, bodyStartY = bodyStartY)
        if (rawTimeRows.size < 3) return null

        val dayBlocks = groupIntoDayBlocks(page, header, sectionsWithRooms, rawTimeRows, bodyStartY)
        if (dayBlocks.isEmpty()) return null

        val allRawSlots = mutableListOf<ParsedSlot>()
        val warnings = mutableListOf(
            ScanWarning(
                flag = ScanFlag.NO_RULING_LINES_FALLBACK,
                message = "Detected multi-section day-block timetable (${sectionsWithRooms.joinToString(", ") { it.label }}) — please verify before importing.",
                severity = Confidence.AMBER,
            ),
        )

        val uniquePeriodColumns = LinkedHashMap<Pair<Int, Int>, ColumnModel>()

        for (block in dayBlocks) {
            for (row in block.rows) {
                uniquePeriodColumns.getOrPut(row.startMinutes to row.endMinutes) {
                    ColumnModel(
                        index = uniquePeriodColumns.size + 1,
                        kind = if (row.isLunch) ColumnKind.LUNCH else ColumnKind.SLOT,
                        startTime = HeaderTimeParser.formatMinutes(row.startMinutes),
                        endTime = HeaderTimeParser.formatMinutes(row.endMinutes),
                        startTimeMinutes = row.startMinutes,
                        endTimeMinutes = row.endMinutes,
                        x0 = header.timeColX0,
                        x1 = header.timeColX1,
                        headerText = row.rawText,
                    )
                }
            }

            // Detect cross-section merged banners within this day block first so their words are not
            // re-parsed inside individual section columns.
            val consumedWords = HashSet<GeoWord>()
            val bannerSlots = extractCrossSectionBanners(
                page = page,
                block = block,
                sections = sectionsWithRooms,
                consumedWords = consumedWords,
            )
            allRawSlots.addAll(bannerSlots)

            // Parse regular section cells for each non-lunch row.
            for ((rowIdx, row) in block.rows.withIndex()) {
                if (row.isLunch) continue
                val startStr = HeaderTimeParser.formatMinutes(row.startMinutes)
                val endStr = HeaderTimeParser.formatMinutes(row.endMinutes)

                for (sec in sectionsWithRooms) {
                    val cellWords = page.words.filter { w ->
                        w !in consumedWords &&
                            w.cx >= sec.x0 && w.cx < sec.x1 &&
                            w.cy >= row.y0 && w.cy < row.y1
                    }
                    if (cellWords.isEmpty()) continue
                    val lines = GridBuilder.joinWordsAsLines(cellWords, yTolerance = 4.5)
                    val joined = lines.joinToString(" ").replace(MULTI_SPACE_REGEX, " ").trim()
                    if (joined.isEmpty()) continue
                    if (LUNCH_ROW_REGEX.containsMatchIn(joined) || SubjectNameNormalizer.isNonAcademicActivity(joined)) {
                        continue
                    }
                    // Skip fragments of a banner line that weren't consumed earlier
                    if (looksLikeBannerLine(joined) && parseTargetSections(joined, sectionsWithRooms).isNotEmpty()) {
                        continue
                    }
                    if (looksLikeUnrelatedProgramBanner(joined, sectionsWithRooms)) {
                        continue
                    }

                    val (componentType, rawTypeChar) = detectComponentType(joined)
                    val cleanedSubject = cleanCellSubjectName(joined)
                    if (cleanedSubject.isEmpty()) continue

                    allRawSlots.add(
                        ParsedSlot(
                            subjectCode = "",
                            subjectName = cleanedSubject,
                            componentTypeRaw = rawTypeChar,
                            componentType = componentType,
                            dayOfWeek = block.dayOfWeek,
                            startTime = startStr,
                            endTime = endStr,
                            room = sec.room,
                            section = sec.label,
                            batch = null,
                            instructor = null,
                            units = null,
                            confidence = Confidence.AMBER,
                            flags = setOf(ScanFlag.NO_RULING_LINES_FALLBACK),
                            provenance = Provenance(
                                page = page.pageNumber,
                                cellRef = "${block.dayLabel}/${sec.shortCode}/r${rowIdx + 1}",
                                bbox = null,
                                rawText = joined,
                            ),
                        ),
                    )
                }
            }
        }

        val sortedRaw = allRawSlots.sortedWith(
            compareBy(
                { it.dayOfWeek },
                { it.section.orEmpty().uppercase() },
                { parseHHmm(it.startTime) },
                { parseHHmm(it.endTime) },
                { canonicalCellKey(it.subjectName) },
                { it.room },
            ),
        )
        val mergedAll = mergeConsecutiveSectionSlots(sortedRaw)

        // Apply optional section filter (matching SectionFilter semantics cleanly).
        val targetSection = selectedSection?.trim()?.uppercase()?.ifEmpty { null }
        val filteredSlots = if (targetSection != null) {
            mergedAll.filter { slot ->
                val sec = slot.section?.trim()?.uppercase().orEmpty()
                sec == targetSection || matchesShortSectionCode(sec, targetSection)
            }
        } else {
            mergedAll
        }

        val subjects = buildSubjects(filteredSlots)
        val sectionLabels = sectionsWithRooms.map { it.label }
        val detectedSections = sectionLabels.map { DetectedSection(label = it, code = it) }
        val columns = uniquePeriodColumns.values
            .sortedBy { it.startTimeMinutes ?: 0 }
            .mapIndexed { idx, col -> col.copy(index = idx + 1) }

        val cellGrid = CellGrid(
            pageCount = 1,
            columns = columns,
            rows = emptyList(),
            facultyByInitials = emptyMap(),
            legendByCourse = emptyMap(),
            headerWarnings = warnings,
        )

        val scanResult = ScanResult(
            metadata = ChartMetadata(
                chartTitle = "Section-Column Timetable",
                isSingleSection = detectedSections.size <= 1,
                pageCount = 1,
                sourceKind = "section_column_table",
            ),
            sections = detectedSections,
            subjects = subjects,
            slots = filteredSlots,
            draftSlots = emptyList(),
            cellGrid = cellGrid,
            warnings = warnings,
        )

        val vocab = DocumentVocabulary(
            sections = sectionLabels.toSet(),
            batches = emptySet(),
            batchPrefixes = emptySet(),
            isSingleSection = sectionLabels.size <= 1,
        )

        return ChartParseResult(
            pdfPages = listOf(page.pageNumber),
            columns = columns,
            legend = ParsedLegend(emptyMap(), emptyMap()),
            vocabulary = vocab,
            hourlyBlocks = emptyList(),
            filteredHourlyBlocks = emptyList(),
            scanResult = scanResult,
            headerWarnings = warnings,
            hoursMismatchMessages = emptyList(),
            legendMismatchCount = 0,
            usedRulelessFallback = true,
        )
    }

    /** Convenience wrapper returning only [ScanResult] for [ImageTimetablePipeline]. */
    fun tryParse(
        page: PageGeometry,
        selectedSection: String? = null,
        defaultLabUnits: Int = 1,
    ): ScanResult? = tryParseChart(page, selectedSection, defaultLabUnits)?.scanResult

    // -------------------------------------------------------------------------
    // Header & Room Sub-Header Detection
    // -------------------------------------------------------------------------

    private fun detectHeader(page: PageGeometry): DetectedHeader? {
        if (page.words.isEmpty()) return null

        // Group words into horizontal lines to find the row containing "Time" + >= 2 section headers.
        val lines = GridBuilder.groupWordsIntoLines(page.words, yTolerance = 6.0)
        for (line in lines) {
            val timeWord = line.firstOrNull { TIME_WORD_REGEX.matches(it.text.trim()) } ?: continue
            val sectionHits = extractSectionHeadersFromLine(line, afterX = timeWord.x1)
            if (sectionHits.size < 2) continue

            val headerY0 = line.minOf { it.y0 }
            val headerY1 = line.maxOf { it.y1 }
            val dayColWord = line.firstOrNull {
                val t = it.text.trim().lowercase()
                t == "day" || t == "days"
            }
            val periodWord = line.firstOrNull {
                val t = it.text.trim().lowercase()
                t == "period" || t == "periods" || t == "pd"
            }
            val dayColX1 = when {
                dayColWord != null && periodWord != null -> (dayColWord.x1 + periodWord.x0) / 2.0
                dayColWord != null -> dayColWord.x1 + 8.0
                else -> (timeWord.x0 * 0.5).coerceAtLeast(30.0)
            }
            val timeColX0 = when {
                periodWord != null -> (periodWord.x1 + timeWord.x0) / 2.0
                dayColWord != null -> (dayColWord.x1 + timeWord.x0) / 2.0
                else -> (timeWord.x0 - 10.0).coerceAtLeast(0.0)
            }
            val firstSec = sectionHits.first()
            val timeColX1 = (timeWord.x1 + firstSec.headerWordX0) / 2.0

            // Compute X boundaries for each section column.
            val boundedSections = sectionHits.mapIndexed { i, hit ->
                val x0 = if (i == 0) timeColX1 else (sectionHits[i - 1].headerCx + hit.headerCx) / 2.0
                val x1 = if (i == sectionHits.lastIndex) page.width else (hit.headerCx + sectionHits[i + 1].headerCx) / 2.0
                hit.copy(x0 = x0, x1 = x1)
            }

            return DetectedHeader(
                headerY0 = headerY0,
                headerY1 = headerY1,
                timeColX0 = timeColX0,
                timeColX1 = timeColX1,
                dayColX1 = dayColX1,
                sections = boundedSections,
            )
        }
        return null
    }

    private fun extractSectionHeadersFromLine(line: List<GeoWord>, afterX: Double): List<SectionColumn> {
        val candidates = line.filter { it.x0 >= afterX - 2.0 }.sortedBy { it.x0 }
        val result = mutableListOf<SectionColumn>()
        var i = 0
        while (i < candidates.size) {
            val w = candidates[i]
            val text = w.text.trim()

            // Two-word token like "Section" + "A" or "Batch" + "1" (checked first so "Section" never matches "Sec"+"tion").
            if (SECTION_START_REGEX.matches(text) && i + 1 < candidates.size) {
                val next = candidates[i + 1]
                val nextText = next.text.trim().trimEnd(',', ':', ';')
                if (nextText.matches(Regex("""^[A-Za-z0-9]{1,6}$""")) && next.x0 - w.x1 <= 24.0) {
                    val code = nextText.uppercase()
                    val label = "${text.replaceFirstChar { it.uppercaseChar() }} $code"
                    result.add(
                        SectionColumn(
                            index = result.size,
                            label = label,
                            shortCode = code,
                            headerWordX0 = w.x0,
                            headerWordX1 = next.x1,
                            headerCx = (w.x0 + next.x1) / 2.0,
                            x0 = w.x0,
                            x1 = next.x1,
                        ),
                    )
                    i += 2
                    continue
                }
            }

            // Combined token like "Sec-A", "Section-A", "SectionA", or "Batch1"
            val combined = if (!SECTION_START_REGEX.matches(text)) SECTION_COMBINED_REGEX.matchEntire(text) else null
            if (combined != null) {
                val code = combined.groupValues[1].uppercase()
                val label = text.replace(MULTI_SPACE_REGEX, " ").trim()
                result.add(
                    SectionColumn(
                        index = result.size,
                        label = label,
                        shortCode = code,
                        headerWordX0 = w.x0,
                        headerWordX1 = w.x1,
                        headerCx = (w.x0 + w.x1) / 2.0,
                        x0 = w.x0,
                        x1 = w.x1,
                    ),
                )
                i++
                continue
            }
            i++
        }
        return result
    }

    private fun detectRoomSubHeader(
        page: PageGeometry,
        header: DetectedHeader,
    ): Pair<List<SectionColumn>, Double> {
        val candidateWords = page.words.filter { w ->
            w.y0 >= header.headerY1 - 1.0 && w.y0 <= header.headerY1 + 32.0 && w.cx >= header.timeColX1
        }
        if (candidateWords.isEmpty()) return header.sections to header.headerY1

        // Find the first line directly under the section header row.
        val firstLine = GridBuilder.groupWordsIntoLines(candidateWords, yTolerance = 6.0).firstOrNull()
            ?: return header.sections to header.headerY1
        val joined = firstLine.joinToString(" ") { it.text }

        // If this line contains a time token or looks like a regular class row, no sub-header exists.
        if (TIME_TOKEN_REGEX.containsMatchIn(joined) || !ROOM_SUBHEADER_REGEX.containsMatchIn(joined)) {
            return header.sections to header.headerY1
        }

        // Check that words in the time column on this same band do NOT contain a time range.
        val lineY0 = firstLine.minOf { it.y0 }
        val lineY1 = firstLine.maxOf { it.y1 }
        val timeColSameBand = page.words.filter { w ->
            w.cx >= header.timeColX0 - 4.0 && w.cx < header.timeColX1 + 4.0 &&
                w.cy >= lineY0 - 2.0 && w.cy <= lineY1 + 2.0
        }
        if (timeColSameBand.any { TIME_TOKEN_REGEX.containsMatchIn(it.text) }) {
            return header.sections to header.headerY1
        }

        val updatedSections = header.sections.map { sec ->
            val wordsInCol = firstLine.filter { w -> w.cx >= sec.x0 && w.cx < sec.x1 }.sortedBy { it.x0 }
            val roomText = wordsInCol.joinToString(" ") { it.text.trim() }
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            if (roomText.isNotEmpty()) sec.copy(room = roomText) else sec
        }
        return updatedSections to (lineY1 + 1.0)
    }

    // -------------------------------------------------------------------------
    // Time Rows & Day-Block Grouping (handles vertical stacked day letters!)
    // -------------------------------------------------------------------------

    private fun extractTimeRows(
        page: PageGeometry,
        header: DetectedHeader,
        bodyStartY: Double,
    ): List<TimeRowEntry> {
        val timeWords = page.words.filter { w ->
            w.y0 >= bodyStartY - 2.0 &&
                w.cx >= header.timeColX0 - 8.0 && w.cx < header.timeColX1 + 4.0 &&
                (TIME_TOKEN_REGEX.containsMatchIn(w.text) || w.text.trim() in setOf("-", "–", "—", "to"))
        }
        if (timeWords.isEmpty()) return emptyList()

        // Cluster vertically into row entries (within ~8pt baseline tolerance).
        val groupedLines = GridBuilder.groupWordsIntoLines(timeWords, yTolerance = 6.0)
        val rawRows = groupedLines.mapNotNull { line ->
            val text = line.joinToString(" ") { it.text.trim() }
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            val range = HeaderTimeParser.parseRangeMinutes(text) ?: return@mapNotNull null
            val rawHour = Regex("""^(\d{1,2})\s*[:.]""").find(text)?.groupValues?.get(1)?.toIntOrNull()
                ?: (range.first / 60)
            val y0 = line.minOf { it.y0 }
            val y1 = line.maxOf { it.y1 }
            Triple(Triple(y0, y1, (y0 + y1) / 2.0), Triple(text, rawHour, range), line)
        }.sortedBy { it.first.third }

        if (rawRows.isEmpty()) return emptyList()

        // Compute tight row Y-bands from midpoints between adjacent time rows.
        val rowHeights = rawRows.zipWithNext().map { (a, b) -> b.first.third - a.first.third }
            .filter { it in 6.0..60.0 }
            .sorted()
        val medianPitch = if (rowHeights.isNotEmpty()) rowHeights[rowHeights.size / 2] else 14.0
        val halfPitch = medianPitch / 2.0

        return rawRows.mapIndexed { idx, (ys, info, _) ->
            val cy = ys.third
            val (text, rawHour, range) = info
            val prevCy = rawRows.getOrNull(idx - 1)?.first?.third
            val nextCy = rawRows.getOrNull(idx + 1)?.first?.third
            val bandY0 = if (prevCy != null && cy - prevCy <= medianPitch * 1.8) {
                (prevCy + cy) / 2.0
            } else {
                (cy - halfPitch).coerceAtLeast(bodyStartY)
            }
            val bandY1 = if (nextCy != null && nextCy - cy <= medianPitch * 1.8) {
                (cy + nextCy) / 2.0
            } else {
                cy + halfPitch
            }
            TimeRowEntry(
                y0 = bandY0,
                y1 = bandY1,
                cy = cy,
                rawText = text,
                rawStartHour = rawHour,
                startMinutes = range.first,
                endMinutes = range.second,
                isLunch = false,
            )
        }
    }

    private fun groupIntoDayBlocks(
        page: PageGeometry,
        header: DetectedHeader,
        sections: List<SectionColumn>,
        timeRows: List<TimeRowEntry>,
        bodyStartY: Double,
    ): List<DayBlock> {
        val rawBlocks = mutableListOf<MutableList<TimeRowEntry>>()
        for (row in timeRows) {
            val current = rawBlocks.lastOrNull()
            if (current == null) {
                rawBlocks.add(mutableListOf(row))
                continue
            }
            val prev = current.last()
            val startsNewBlock = isTimeSequenceReset(prev, row)
            if (startsNewBlock) {
                rawBlocks.add(mutableListOf(row))
            } else {
                current.add(row)
            }
        }

        val results = mutableListOf<DayBlock>()
        var detectedCount = 0

        for ((blockIdx, blockRows) in rawBlocks.withIndex()) {
            val blockY0 = blockRows.minOf { it.y0 }
            val blockY1 = blockRows.maxOf { it.y1 }

            // Roll forward ambiguous 12-hour afternoon times within each day block independently.
            val rolledRows = applyDayBlock12HourRollover(blockRows).map { row ->
                val rowWords = page.words.filter { w ->
                    w.cx >= header.timeColX1 && w.cy >= row.y0 && w.cy < row.y1
                }
                val rowText = rowWords.sortedBy { it.x0 }.joinToString(" ") { it.text.trim() }
                val isLunchRow = rowText.isNotEmpty() &&
                    LUNCH_ROW_REGEX.containsMatchIn(rowText) &&
                    sections.count { sec ->
                        rowWords.any { it.cx >= sec.x0 && it.cx < sec.x1 }
                    } <= 2
                // Even if "LUNCH BREAK" happens to sit centered across 2 columns, mark lunch if it's purely lunch words
                val strippedLunch = rowText.replace(LUNCH_ROW_REGEX, "").replace(Regex("""[^A-Za-z]"""), "")
                val pureLunch = LUNCH_ROW_REGEX.containsMatchIn(rowText) && strippedLunch.length <= 2
                row.copy(isLunch = isLunchRow || pureLunch)
            }

            // Reconstruct day label from column 0 (supports vertically stacked single letters like M\nO\nN\nD\nA\nY).
            val dayWords = page.words.filter { w ->
                w.cx < header.dayColX1 &&
                    w.cy >= blockY0 - 4.0 && w.cy <= blockY1 + 4.0 &&
                    w.y0 >= bodyStartY - 2.0
            }
            val detectedDay = detectStackedOrHorizontalDay(dayWords)
            if (detectedDay != null) detectedCount++

            val (dayOfWeek, dayLabel) = detectedDay ?: fallbackDayForIndex(blockIdx)
            results.add(
                DayBlock(
                    dayOfWeek = dayOfWeek,
                    dayLabel = dayLabel,
                    y0 = blockY0,
                    y1 = blockY1,
                    rows = rolledRows,
                ),
            )
        }

        // Require at least one recognized day label in the document to avoid false positives.
        return if (detectedCount >= 1) results else emptyList()
    }

    private fun isTimeSequenceReset(prev: TimeRowEntry, curr: TimeRowEntry): Boolean {
        val ph = prev.rawStartHour
        val ch = curr.rawStartHour
        // Morning start (7..11) following noon/afternoon (12, 1..6, 13..20)
        if (ch in 7..11 && (ph in 1..6 || ph >= 12)) return true
        // Explicit 24h backward jump
        if (curr.startMinutes + 60 < prev.startMinutes && curr.rawStartHour in 7..11) return true
        return false
    }

    private fun applyDayBlock12HourRollover(rows: List<TimeRowEntry>): List<TimeRowEntry> {
        var maxSeenStart = -1
        return rows.map { row ->
            var s = row.startMinutes
            var e = row.endMinutes
            val dur = e - s
            if (dur in 20..240 &&
                maxSeenStart >= 10 * 60 &&
                s in 60..(7 * 60 + 59) &&
                s + 12 * 60 > maxSeenStart
            ) {
                val rs = s + 12 * 60
                val re = e + 12 * 60
                if (re <= 24 * 60 && rs < re) {
                    s = rs
                    e = re
                }
            }
            if (s > maxSeenStart && dur in 20..240) {
                maxSeenStart = s
            }
            row.copy(startMinutes = s, endMinutes = e)
        }
    }

    /**
     * Reconstructs a day-of-week label from column 0 words, supporting both normal labels
     * (`MONDAY`, `Mon`) and **vertically stacked single letters** (`M`, `O`, `N`, `D`, `A`, `Y`
     * or `W`, `E`, `D`, `N`, `E`, `S`, `DAY`).
     */
    internal fun detectStackedOrHorizontalDay(dayWords: List<GeoWord>): Pair<Int, String>? {
        if (dayWords.isEmpty()) return null
        // Sort strictly top-to-bottom then left-to-right so single vertical letters join in order.
        val letters = dayWords
            .sortedWith(compareBy({ it.cy }, { it.x0 }))
            .joinToString("") { it.text }
            .filter { it.isLetter() }
            .lowercase()
        if (letters.length < 3) return null
        return when {
            letters.startsWith("mon") -> 1 to "mon"
            letters.startsWith("tue") -> 2 to "tue"
            letters.startsWith("wed") -> 3 to "wed"
            letters.startsWith("thu") -> 4 to "thu"
            letters.startsWith("fri") -> 5 to "fri"
            letters.startsWith("sat") -> 6 to "sat"
            letters.startsWith("sun") -> 7 to "sun"
            else -> null
        }
    }

    private fun fallbackDayForIndex(idx: Int): Pair<Int, String> = when (idx % 7) {
        0 -> 1 to "mon"
        1 -> 2 to "tue"
        2 -> 3 to "wed"
        3 -> 4 to "thu"
        4 -> 5 to "fri"
        5 -> 6 to "sat"
        else -> 7 to "sun"
    }

    // -------------------------------------------------------------------------
    // Cross-Section Merged Banner Expansion
    // -------------------------------------------------------------------------

    private fun extractCrossSectionBanners(
        page: PageGeometry,
        block: DayBlock,
        sections: List<SectionColumn>,
        consumedWords: MutableSet<GeoWord>,
    ): List<ParsedSlot> {
        val slots = mutableListOf<ParsedSlot>()
        val firstSectionX0 = sections.first().x0
        val blockWords = page.words.filter { w ->
            w.cx >= firstSectionX0 && w.cy >= block.y0 && w.cy < block.y1
        }
        if (blockWords.isEmpty()) return emptyList()

        val lines = GridBuilder.groupWordsIntoLines(blockWords, yTolerance = 6.0)
        // Split each horizontal row line into contiguous X-gap phrase clusters so a merged banner
        // occupying Sections C–E never swallows regular classes in Sections A–B on the same row.
        val clusters = lines.flatMap { splitLineByHorizontalGap(it, maxWordGap = 22.0) }
        for (line in clusters) {
            val joined = line.joinToString(" ") { it.text.trim() }
                .replace(MULTI_SPACE_REGEX, " ")
                .trim()
            if (joined.isEmpty() || LUNCH_ROW_REGEX.containsMatchIn(joined)) continue

            // A cross-section banner explicitly mentions multiple sections / time override
            // (or targets unrelated programs like B.Arch. only).
            val isBanner = looksLikeBannerLine(joined)
            if (!isBanner) continue

            val targets = parseTargetSections(joined, sections)
            if (targets.isEmpty()) {
                // Banner strictly for an unrelated program (e.g. "3:30-5:30PM; PHE (B.Arch. students)").
                if (looksLikeUnrelatedProgramBanner(joined, sections)) {
                    consumedWords.addAll(line)
                }
                continue
            }

            // Resolve explicit time override (e.g. "3:30-5:30PM;") or fall back to enclosing row time.
            val lineCy = line.map { it.cy }.average()
            val enclosingRow = block.rows.minByOrNull { abs(it.cy - lineCy) }
            val (startMins, endMins, subjectPart) = parseBannerTimeAndBody(joined, enclosingRow)
            if (startMins >= endMins || subjectPart.isEmpty()) continue

            val (componentType, rawTypeChar) = detectComponentType(subjectPart)
            val cleanSubject = cleanCellSubjectName(subjectPart)
            if (cleanSubject.isEmpty()) continue

            val startStr = HeaderTimeParser.formatMinutes(startMins)
            val endStr = HeaderTimeParser.formatMinutes(endMins)
            for (sec in targets) {
                slots.add(
                    ParsedSlot(
                        subjectCode = "",
                        subjectName = cleanSubject,
                        componentTypeRaw = rawTypeChar,
                        componentType = componentType,
                        dayOfWeek = block.dayOfWeek,
                        startTime = startStr,
                        endTime = endStr,
                        room = "",
                        section = sec.label,
                        batch = null,
                        instructor = null,
                        units = null,
                        confidence = Confidence.AMBER,
                        flags = setOf(ScanFlag.NO_RULING_LINES_FALLBACK),
                        provenance = Provenance(
                            page = page.pageNumber,
                            cellRef = "${block.dayLabel}/${sec.shortCode}/banner",
                            bbox = null,
                            rawText = joined,
                        ),
                    ),
                )
            }
            consumedWords.addAll(line)
        }
        return slots
    }

    private fun splitLineByHorizontalGap(line: List<GeoWord>, maxWordGap: Double): List<List<GeoWord>> {
        if (line.size <= 1) return listOf(line)
        val sorted = line.sortedBy { it.x0 }
        val result = mutableListOf<MutableList<GeoWord>>()
        for (w in sorted) {
            val last = result.lastOrNull()
            if (last == null || w.x0 - last.last().x1 > maxWordGap) {
                result.add(mutableListOf(w))
            } else {
                last.add(w)
            }
        }
        return result
    }

    private fun looksLikeBannerLine(text: String): Boolean {
        if (BANNER_LEADING_TIME_REGEX.containsMatchIn(text)) return true
        if (SECTION_RANGE_REGEX.containsMatchIn(text)) return true
        if (Regex("""\bfor\s+(?:sections?|sec\.?|batches?|groups?)\b""", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
            return true
        }
        return false
    }

    private fun looksLikeUnrelatedProgramBanner(text: String, sections: List<SectionColumn>): Boolean {
        if (!BANNER_LEADING_TIME_REGEX.containsMatchIn(text)) return false
        return parseTargetSections(text, sections).isEmpty()
    }

    private fun parseBannerTimeAndBody(
        text: String,
        fallbackRow: TimeRowEntry?,
    ): Triple<Int, Int, String> {
        val m = BANNER_LEADING_TIME_REGEX.find(text)
        if (m != null) {
            val timePart = m.groupValues[1]
            val rest = m.groupValues[2].trim()
            val parsed = HeaderTimeParser.parseRangeMinutes(timePart)
            if (parsed != null) {
                var (s, e) = parsed
                // Roll afternoon banner times forward if written without PM (e.g., 2:30-4:30)
                if (s in 60..(6 * 60 + 59) && e <= 12 * 60) {
                    s += 12 * 60
                    e += 12 * 60
                }
                val subject = rest.replace(BANNER_SUBJECT_CLEANUP_REGEX, "").trim(' ', ';', ':', '-', '/')
                return Triple(s, e, subject)
            }
        }
        val subject = text.replace(BANNER_SUBJECT_CLEANUP_REGEX, "").trim(' ', ';', ':', '-', '/')
        val s = fallbackRow?.startMinutes ?: 0
        val e = fallbackRow?.endMinutes ?: 0
        return Triple(s, e, subject)
    }

    private fun parseTargetSections(text: String, sections: List<SectionColumn>): List<SectionColumn> {
        val matched = LinkedHashSet<SectionColumn>()

        // 1. Check range patterns first (e.g., "Sections A to E", "Section C-E")
        for (rangeMatch in SECTION_RANGE_REGEX.findAll(text)) {
            val from = rangeMatch.groupValues[1].uppercase()
            val to = rangeMatch.groupValues[2].uppercase()
            if (from.length == 1 && to.length == 1 && from[0] in 'A'..'Z' && to[0] in 'A'..'Z' && from[0] <= to[0]) {
                for (ch in from[0]..to[0]) {
                    val code = ch.toString()
                    sections.firstOrNull { it.shortCode.equals(code, ignoreCase = true) }?.let { matched.add(it) }
                }
            } else {
                val fromIdx = sections.indexOfFirst { it.shortCode.equals(from, ignoreCase = true) }
                val toIdx = sections.indexOfFirst { it.shortCode.equals(to, ignoreCase = true) }
                if (fromIdx >= 0 && toIdx >= fromIdx) {
                    for (idx in fromIdx..toIdx) matched.add(sections[idx])
                }
            }
        }

        // 2. Check list patterns (e.g., "for Section C,D & E", "for Section A & B")
        for (listMatch in SECTION_LIST_REGEX.findAll(text)) {
            val rawList = listMatch.groupValues[1]
            val tokens = rawList.split(Regex("""\s*(?:,|&|/|\band\b)\s*""", RegexOption.IGNORE_CASE))
                .map { it.trim().uppercase() }
                .filter { it.isNotEmpty() }
            for (tok in tokens) {
                sections.firstOrNull { it.shortCode.equals(tok, ignoreCase = true) }?.let { matched.add(it) }
            }
        }

        return matched.sortedBy { it.index }
    }

    // -------------------------------------------------------------------------
    // Helpers & Consecutive Slot Merging
    // -------------------------------------------------------------------------

    private fun detectComponentType(text: String): Pair<ComponentType, String> {
        val paren = COMPONENT_PAREN_REGEX.find(text)?.groupValues?.get(1)?.uppercase()
        return when {
            paren == "P" -> ComponentType.LAB to "P"
            paren == "T" -> ComponentType.TUTORIAL to "T"
            paren == "L" -> ComponentType.LECTURE to "L"
            COMPONENT_LAB_REGEX.containsMatchIn(text) -> ComponentType.LAB to "P"
            COMPONENT_TUT_REGEX.containsMatchIn(text) -> ComponentType.TUTORIAL to "T"
            else -> ComponentType.LECTURE to "L"
        }
    }

    private fun cleanCellSubjectName(raw: String): String {
        return raw
            .replace(SLASH_SPACE_REGEX, "/")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .let { s ->
                // Strip trailing (L)/(T)/(P) marker for display while keeping the rest intact.
                val withoutParen = SubjectNameNormalizer.stripComponentSuffix(s)
                if (withoutParen.isNotEmpty()) withoutParen else s
            }
    }

    private fun canonicalCellKey(name: String): String =
        name.lowercase().replace(Regex("""[\s.\-_/]+"""), "")

    private fun matchesShortSectionCode(fullSection: String, target: String): Boolean {
        val stripped = fullSection.replace(Regex("""^(?:SECTION|SEC\.?|BATCH|GROUP|DIV\.?|BRANCH)\s*"""), "").trim()
        return stripped.isNotEmpty() && stripped.equals(target, ignoreCase = true)
    }

    /**
     * Merges consecutive identical slots within the same `(dayOfWeek, section, componentType, room)`
     * when the gap between `earlier.endTime` and `later.startTime` is `0..MAX_CONSECUTIVE_GAP_MINUTES`
     * (handles 5-minute passing gaps like `09:00-09:55` + `10:00-10:55` -> `09:00-10:55`).
     */
    private fun mergeConsecutiveSectionSlots(sortedSlots: List<ParsedSlot>): List<ParsedSlot> {
        if (sortedSlots.size <= 1) return sortedSlots
        val merged = mutableListOf<ParsedSlot>()
        for (candidate in sortedSlots) {
            val matchIdx = merged.indexOfLast { prev ->
                prev.dayOfWeek == candidate.dayOfWeek &&
                    prev.section.orEmpty().equals(candidate.section.orEmpty(), ignoreCase = true) &&
                    prev.componentType == candidate.componentType &&
                    prev.room.equals(candidate.room, ignoreCase = true) &&
                    canonicalCellKey(prev.subjectName) == canonicalCellKey(candidate.subjectName) &&
                    isConsecutiveWithinGap(prev.endTime, candidate.startTime)
            }
            if (matchIdx >= 0) {
                val prev = merged[matchIdx]
                merged[matchIdx] = prev.copy(
                    endTime = candidate.endTime,
                    provenance = mergeProvenance(prev.provenance, candidate.provenance),
                    flags = prev.flags + candidate.flags,
                )
            } else {
                merged.add(candidate)
            }
        }
        return merged
    }

    private fun isConsecutiveWithinGap(earlierEnd: String, laterStart: String): Boolean {
        val gap = parseHHmm(laterStart) - parseHHmm(earlierEnd)
        return gap in 0..MAX_CONSECUTIVE_GAP_MINUTES
    }

    private fun mergeProvenance(first: Provenance?, second: Provenance?): Provenance? {
        if (first == null) return second
        if (second == null) return first
        val refs = listOf(first.cellRef, second.cellRef).filter { it.isNotBlank() }.distinct()
        val texts = listOf(first.rawText, second.rawText).filter { it.isNotBlank() }.distinct()
        return first.copy(
            cellRef = refs.joinToString("+"),
            rawText = texts.joinToString("\n"),
        )
    }

    private fun buildSubjects(slots: List<ParsedSlot>): List<ParsedSubject> {
        val seenKeys = LinkedHashSet<String>()
        val subjects = mutableListOf<ParsedSubject>()
        for (slot in slots) {
            val key = canonicalCellKey(slot.subjectName)
            if (key.isNotEmpty() && seenKeys.add(key)) {
                subjects.add(
                    ParsedSubject(
                        code = slot.subjectCode,
                        name = slot.subjectName,
                        instructor = slot.instructor.orEmpty(),
                        flags = slot.flags,
                        confidence = slot.confidence,
                    ),
                )
            }
        }
        return subjects
    }

    private fun parseHHmm(value: String): Int {
        val parts = value.split(':')
        if (parts.size != 2) return 0
        val h = parts[0].toIntOrNull() ?: 0
        val m = parts[1].toIntOrNull() ?: 0
        return h * 60 + m
    }
}
