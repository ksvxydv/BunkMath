package io.github.ksvxydv.bunkmath.scan

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import io.github.ksvxydv.bunkmath.data.scan.pdf.PdfBoxGeometrySource
import io.github.ksvxydv.bunkmath.domain.scan.engine.HeaderTimeParser
import io.github.ksvxydv.bunkmath.domain.scan.geometry.PdfExtractionResult
import io.github.ksvxydv.bunkmath.domain.scan.geometry.PdfPageClassifier
import io.github.ksvxydv.bunkmath.domain.scan.geometry.PdfRoutingDecision
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

/**
 * Regression tests for the real-device Android `PdfBox-Android` failures observed on the 2nd-sem ECM PDF:
 * 1. Bogus oversized `fontSizeInPt` (e.g. `327pt` when `heightDir` is normal ~10pt) must never fuse rows.
 * 2. Compound multi-subpath filled borders (multiple vertical dividers in one `f` fill path) must emit every ruling line.
 * 3. `HeaderTimeParser` must never roll `1:00-12:00` forward into invalid `13:00-12:00` (`start >= end`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class PdfBoxBugRegressionTest {

    private lateinit var source: PdfBoxGeometrySource

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        PDFBoxResourceLoader.init(context)
        source = PdfBoxGeometrySource(context)
    }

    @Test
    fun compoundMultiSubpathFilledBorders_emitAllVerticalAndHorizontalRules() = runTest {
        val pdfBytes = ByteArrayOutputStream().use { out ->
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle(792f, 612f))
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.setNonStrokingColor(0f, 0f, 0f)
                    // Draw 6 vertical thin filled subpaths in ONE single fillPath() call (no `re`, pure m/l/l/l/h)
                    val xs = listOf(54f, 120f, 180f, 240f, 300f, 360f)
                    for (x in xs) {
                        cs.moveTo(x, 400f)
                        cs.lineTo(x + 0.6f, 400f)
                        cs.lineTo(x + 0.6f, 520f)
                        cs.lineTo(x, 520f)
                        cs.closePath()
                    }
                    cs.fill()

                    // Draw horizontal rules
                    val ys = listOf(400f, 440f, 480f, 520f)
                    for (y in ys) {
                        cs.moveTo(54f, y)
                        cs.lineTo(360f, y)
                        cs.lineTo(360f, y + 0.6f)
                        cs.lineTo(54f, y + 0.6f)
                        cs.closePath()
                    }
                    cs.fill()
                }
                doc.save(out)
            }
            out.toByteArray()
        }

        val extraction = source.extract(ByteArrayInputStream(pdfBytes))
        assertTrue("Expected extraction Success, got $extraction", extraction is PdfExtractionResult.Success)
        val segs = (extraction as PdfExtractionResult.Success).document.pages.single().geometry.segments

        val verticalXs = segs
            .filter { kotlin.math.abs(it.x1 - it.x0) <= 1.0 && (it.y1 - it.y0) >= 100.0 }
            .map { ((it.x0 + it.x1) / 2.0).toInt() }
            .distinct()
            .sorted()
        assertEquals("All 6 compound vertical border subpaths must be emitted", listOf(54, 120, 180, 240, 300, 360), verticalXs)

        val horizontalYs = segs
            .filter { kotlin.math.abs(it.y1 - it.y0) <= 1.0 && (it.x1 - it.x0) >= 250.0 }
            .map { ((it.y0 + it.y1) / 2.0).toInt() }
            .distinct()
            .sorted()
        assertEquals("All 4 compound horizontal border subpaths must be emitted", 4, horizontalYs.size)
    }

    @Test
    fun scaledTextMatrixPdf_doesNotFuseAdjacentRows() = runTest {
        val pdfBytes = ByteArrayOutputStream().use { out ->
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle(792f, 612f))
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    // Draw minimal timetable grid + scaled-matrix words
                    val xs = listOf(54f, 120f, 190f, 260f, 330f, 400f, 470f, 540f)
                    val ys = listOf(400f, 440f, 480f, 520f)
                    for (x in xs) {
                        cs.moveTo(x, ys.first()); cs.lineTo(x + 0.6f, ys.first())
                        cs.lineTo(x + 0.6f, ys.last()); cs.lineTo(x, ys.last()); cs.closePath()
                    }
                    cs.fill()
                    for (y in ys) {
                        cs.moveTo(xs.first(), y); cs.lineTo(xs.last(), y)
                        cs.lineTo(xs.last(), y + 0.6f); cs.lineTo(xs.first(), y + 0.6f); cs.closePath()
                    }
                    cs.fill()

                    // Emit text with fontSize=1f scaled up via text matrix (mirrors Word/Chrome exports)
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 1f)
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(11f, 0f, 0f, 11f, 125f, 545f))
                    cs.showText("Engineering Timetable - Second Semester (Section O)")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 125f, 495f))
                    cs.showText("08:00-09:00")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 195f, 495f))
                    cs.showText("09:00-10:00")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 265f, 495f))
                    cs.showText("10:00-11:00")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 335f, 495f))
                    cs.showText("11:00-12:00")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 405f, 495f))
                    cs.showText("12:00-13:00")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 475f, 495f))
                    cs.showText("13:00-14:00")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 60f, 455f))
                    cs.showText("Monday")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 60f, 415f))
                    cs.showText("Tuesday")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 125f, 455f))
                    cs.showText("PHN12501(P)")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 195f, 455f))
                    cs.showText("PHN12501(P)")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 125f, 415f))
                    cs.showText("MAN12108(L)")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 195f, 415f))
                    cs.showText("AMN12102(L)")
                    cs.setTextMatrix(com.tom_roush.pdfbox.util.Matrix(9f, 0f, 0f, 9f, 60f, 360f))
                    cs.showText("PHN12501=Engineering Physics (2P) MAN12108=Mathematics-II (3L)")
                    cs.endText()
                }
                doc.save(out)
            }
            out.toByteArray()
        }

        val extraction = source.extract(ByteArrayInputStream(pdfBytes))
        assertTrue(extraction is PdfExtractionResult.Success)
        val doc = (extraction as PdfExtractionResult.Success).document
        val words = doc.pages.single().geometry.words.map { it.text }
        assertTrue("Expected distinct 'Monday' word, got $words", "Monday" in words)
        assertTrue("Expected distinct 'Tuesday' word, got $words", "Tuesday" in words)
        assertTrue("Expected distinct 'PHN12501(P)' word, got $words", "PHN12501(P)" in words)
        assertTrue("Expected distinct 'MAN12108(L)' word, got $words", "MAN12108(L)" in words)
        val routing = PdfPageClassifier.classifyDocument(doc)
        assertTrue("Expected OfflineVector routing, got $routing", routing is PdfRoutingDecision.OfflineVector)
    }

    @Test
    fun headerTimeParser_neverRollsClipped1To12IntoInvalid13To12() {
        val headers = listOf(
            1 to "08:00-09:00 Hrs.",
            2 to "09:00-10:00 Hrs.",
            3 to "10:00-11:00 Hrs.",
            4 to "1:00-12:00 rs.",
            5 to "12:00-13:00 Hrs.",
        )
        val (resolved, warnings) = HeaderTimeParser.resolveSequence(headers)
        // Must NOT report "label 13:00" — clipped 1:00-12:00 must never become 13:00-12:00!
        assertFalse(
            "Clipped 1:00-12:00 must never roll to 13:00, got: ${warnings.map { it.message }}",
            warnings.any { it.message.contains("label 13:00") },
        )
        assertEquals("11:00", resolved[3].startTime)
        assertEquals("12:00", resolved[3].endTime)
    }
}
