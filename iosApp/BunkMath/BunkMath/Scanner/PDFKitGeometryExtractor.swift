import BunkMathShared
import CoreGraphics
import Foundation
import PDFKit
import UIKit

/// Result of extracting geometry and page metadata from a local PDF file using `PDFKit`.
nonisolated enum PDFExtractionOutcome {
    case success(PdfDocumentGeometry)
    case failure(kind: PdfErrorKind, message: String)
}

/// Pure on-device PDF geometry extractor powered by `PDFKit` and `CoreGraphics`.
///
/// Converts PDF's bottom-left coordinate origin to top-left origin matching `PdfBox-Android`
/// and `:shared`'s `DeterministicTimetableParser` contract. Never makes network calls.
nonisolated enum PDFKitGeometryExtractor {

    /// Extracts text tokens (with word-level top-left bounding boxes) and vector ruling segments
    /// from a local PDF URL, enforcing `:shared`'s `PdfGeometryLimits`.
    static func extract(url: URL) -> PDFExtractionOutcome {
        let fm = FileManager.default
        guard fm.fileExists(atPath: url.path) else {
            return .failure(kind: .ioError, message: "PDF file could not be found.")
        }

        let fileSize: Int64
        do {
            let attrs = try fm.attributesOfItem(atPath: url.path)
            fileSize = (attrs[.size] as? NSNumber)?.int64Value ?? 0
        } catch {
            return .failure(kind: .ioError, message: "Could not read PDF file attributes.")
        }

        if fileSize <= 0 {
            return .failure(kind: .emptyFile, message: "The selected PDF file is empty.")
        }
        if fileSize > PdfGeometryLimits.shared.MAX_FILE_BYTES {
            let limitMB = PdfGeometryLimits.shared.MAX_FILE_BYTES / (1024 * 1024)
            return .failure(kind: .fileTooLarge, message: "PDF exceeds the \(limitMB) MB limit.")
        }

        guard let document = PDFDocument(url: url) else {
            return .failure(kind: .corruptOrEncrypted, message: "Could not open PDF. It may be corrupt or encrypted.")
        }
        if document.isLocked {
            return .failure(kind: .corruptOrEncrypted, message: "Password-protected PDFs cannot be scanned offline.")
        }

        let pageCount = document.pageCount
        if pageCount <= 0 {
            return .failure(kind: .emptyFile, message: "The selected PDF has no pages.")
        }
        if Int32(pageCount) > PdfGeometryLimits.shared.MAX_PAGES {
            return .failure(
                kind: .tooManyPages,
                message: "PDF has \(pageCount) pages (limit is \(PdfGeometryLimits.shared.MAX_PAGES) pages)."
            )
        }

        var extractedPages: [ExtractedPdfPage] = []
        extractedPages.reserveCapacity(pageCount)

        for index in 0..<pageCount {
            guard let page = document.page(at: index) else { continue }
            let extracted = extractPage(page: page, pageNumber: index + 1)
            extractedPages.append(extracted)
        }

        let docGeometry = PdfDocumentGeometry(pageCount: Int32(pageCount), pages: extractedPages)
        return .success(docGeometry)
    }

    /// Extracts a single `PDFPage` into an `ExtractedPdfPage` with top-left coordinates.
    static func extractPage(page: PDFPage, pageNumber: Int) -> ExtractedPdfPage {
        let cropBox = page.bounds(for: .cropBox)
        let mediaBox = page.bounds(for: .mediaBox)
        let bounds = cropBox.isEmpty ? mediaBox : cropBox
        let transformer = PageCoordTransformer(cropBox: bounds, rotationDegrees: page.rotation)
        let width = transformer.visualWidth
        let height = transformer.visualHeight

        let words = extractWords(from: page, transformer: transformer)
        let segments = extractVectorSegments(from: page, transformer: transformer)

        var totalChars = 0
        var garbledChars = 0
        for word in words {
            for scalar in word.text.unicodeScalars {
                totalChars += 1
                if scalar.value == 0xFFFD || (scalar.value < 0x20 && scalar.value != 0x09 && scalar.value != 0x0A) {
                    garbledChars += 1
                }
            }
        }

        let geometry = PageGeometry(
            pageNumber: Int32(pageNumber),
            width: round2(width),
            height: round2(height),
            words: words,
            segments: segments
        )
        let metadata = PdfPageMetadata(
            pageNumber: Int32(pageNumber),
            width: round2(width),
            height: round2(height),
            rotationDegrees: Int32(transformer.rotationDegrees),
            totalCharCount: Int32(totalChars),
            visibleCharCount: Int32(max(totalChars - garbledChars, 0)),
            invisibleCharCount: 0,
            garbledCharCount: Int32(garbledChars),
            imageCoverageRatio: 0.0,
            imageCount: 0,
            segmentCount: Int32(segments.count),
            invisibleWords: []
        )
        return ExtractedPdfPage(geometry: geometry, metadata: metadata)
    }

    /// Rasterizes a single 0-based PDF page locally to lossless PNG data strictly within `maxRawBytes`.
    /// Used exclusively for on-device OCR fallback or opt-in AI Vision (raw PDFs are never uploaded).
    static func renderPageAsUIImage(url: URL, pageIndex: Int, dpi: CGFloat = 180, maxEdgePx: CGFloat = 1800) -> UIImage? {
        guard let document = PDFDocument(url: url),
              pageIndex >= 0,
              pageIndex < document.pageCount,
              let page = document.page(at: pageIndex) else {
            return nil
        }
        return renderPageAsUIImage(page: page, dpi: dpi, maxEdgePx: maxEdgePx)
    }

    static func renderPageAsUIImage(page: PDFPage, dpi: CGFloat = 180, maxEdgePx: CGFloat = 1800) -> UIImage? {
        let bounds = page.bounds(for: .cropBox)
        let pageW = max(bounds.width, 1)
        let pageH = max(bounds.height, 1)
        let rawScale = dpi / 72.0
        let rawW = pageW * rawScale
        let rawH = pageH * rawScale
        let longest = max(rawW, rawH)
        let clamp = longest > maxEdgePx ? (maxEdgePx / longest) : 1.0
        let targetSize = CGSize(
            width: max(1, (rawW * clamp).rounded()),
            height: max(1, (rawH * clamp).rounded())
        )

        let format = UIGraphicsImageRendererFormat()
        format.scale = 1.0
        format.opaque = true
        let renderer = UIGraphicsImageRenderer(size: targetSize, format: format)
        return renderer.image { ctx in
            let cg = ctx.cgContext
            cg.setFillColor(UIColor.white.cgColor)
            cg.fill(CGRect(origin: .zero, size: targetSize))

            // Flip CoreGraphics context to PDF coordinates and scale page to target size.
            cg.translateBy(x: 0, y: targetSize.height)
            cg.scaleBy(x: targetSize.width / pageW, y: -(targetSize.height / pageH))
            cg.translateBy(x: -bounds.minX, y: -bounds.minY)
            page.draw(with: .cropBox, to: cg)
        }
    }

    // MARK: - Coordinate Normalization (PDF bottom-left -> visual top-left)

    private struct PageCoordTransformer {
        let cropBox: CGRect
        let rotationDegrees: Int

        init(cropBox: CGRect, rotationDegrees: Int) {
            self.cropBox = cropBox
            let rot = ((rotationDegrees % 360) + 360) % 360
            switch rot {
            case 45...134: self.rotationDegrees = 90
            case 135...224: self.rotationDegrees = 180
            case 225...314: self.rotationDegrees = 270
            default: self.rotationDegrees = 0
            }
        }

        var visualWidth: Double {
            let w = Double(max(cropBox.width, 1))
            let h = Double(max(cropBox.height, 1))
            return (rotationDegrees == 90 || rotationDegrees == 270) ? h : w
        }

        var visualHeight: Double {
            let w = Double(max(cropBox.width, 1))
            let h = Double(max(cropBox.height, 1))
            return (rotationDegrees == 90 || rotationDegrees == 270) ? w : h
        }

        func toTopDown(x: Double, y: Double) -> (Double, Double) {
            let cbX0 = Double(cropBox.minX)
            let cbY0 = Double(cropBox.minY)
            let cbW = Double(max(cropBox.width, 1))
            let cbH = Double(max(cropBox.height, 1))
            let lx = x - cbX0
            let ly = y - cbY0
            switch rotationDegrees {
            case 90: return (ly, lx)
            case 180: return (cbW - lx, ly)
            case 270: return (cbH - ly, cbW - lx)
            default: return (lx, cbH - ly)
            }
        }

        func rectToTopLeft(_ rect: CGRect) -> (x0: Double, y0: Double, x1: Double, y1: Double) {
            let p0 = toTopDown(x: Double(rect.minX), y: Double(rect.minY))
            let p1 = toTopDown(x: Double(rect.maxX), y: Double(rect.minY))
            let p2 = toTopDown(x: Double(rect.maxX), y: Double(rect.maxY))
            let p3 = toTopDown(x: Double(rect.minX), y: Double(rect.maxY))
            let xs = [p0.0, p1.0, p2.0, p3.0]
            let ys = [p0.1, p1.1, p2.1, p3.1]
            return (
                x0: xs.min() ?? 0,
                y0: ys.min() ?? 0,
                x1: xs.max() ?? 0,
                y1: ys.max() ?? 0
            )
        }
    }

    private static func round2(_ value: Double) -> Double {
        (value * 100.0).rounded() / 100.0
    }

    // MARK: - Word Extraction (PDF bottom-left -> top-left)

    private static func extractWords(from page: PDFPage, transformer: PageCoordTransformer) -> [GeoWord] {
        guard let pageText = page.string, !pageText.isEmpty else {
            return []
        }

        let nsText = pageText as NSString
        let fullLength = nsText.length
        let whitespace = CharacterSet.whitespacesAndNewlines
        var words: [GeoWord] = []
        var cursor = 0

        while cursor < fullLength {
            // Skip whitespace (handles UTF-16 surrogate pairs cleanly without dropping them).
            while cursor < fullLength {
                let ch = nsText.character(at: cursor)
                if let scalar = UnicodeScalar(ch) {
                    if !whitespace.contains(scalar) { break }
                    cursor += 1
                } else {
                    break
                }
            }
            if cursor >= fullLength { break }

            let start = cursor
            while cursor < fullLength {
                let ch = nsText.character(at: cursor)
                if let scalar = UnicodeScalar(ch) {
                    if whitespace.contains(scalar) { break }
                }
                cursor += 1
            }

            let range = NSRange(location: start, length: cursor - start)
            let token = nsText.substring(with: range).trimmingCharacters(in: whitespace)
            guard !token.isEmpty else { continue }

            guard let selection = page.selection(for: range) else { continue }
            let rawRect = selection.bounds(for: page)
            guard !rawRect.isNull, !rawRect.isEmpty, rawRect.width > 0.1, rawRect.height > 0.1 else {
                continue
            }

            let topLeft = transformer.rectToTopLeft(rawRect)
            words.append(
                GeoWord(
                    text: token,
                    x0: round2(topLeft.x0),
                    y0: round2(topLeft.y0),
                    x1: round2(topLeft.x1),
                    y1: round2(topLeft.y1)
                )
            )
        }

        return words
    }

    /// Converts a PDFKit bottom-left rectangle into top-left coordinates relative to `pageBounds`.
    static func pdfRectToTopLeft(_ rect: CGRect, pageBounds: CGRect) -> (x0: Double, y0: Double, x1: Double, y1: Double) {
        let pageHeight = Double(pageBounds.height)
        let originX = Double(pageBounds.minX)
        let originY = Double(pageBounds.minY)

        let x0 = Double(rect.minX) - originX
        let x1 = Double(rect.maxX) - originX
        let y0 = pageHeight - (Double(rect.maxY) - originY)
        let y1 = pageHeight - (Double(rect.minY) - originY)

        return (
            x0: min(x0, x1),
            y0: min(y0, y1),
            x1: max(x0, x1),
            y1: max(y0, y1)
        )
    }

    // MARK: - Vector Ruling Segment Extraction via CoreGraphics CGPDFOperatorTable

    private final class SegmentCollector {
        private static let thinRectMaxThicknessPt: Double = 3.5
        private static let minSegmentLengthPt: Double = 1.0
        private static let minFilledRectLengthPt: Double = 3.0
        private static let axisAlignTolerancePt: Double = 1.0
        private static let whiteLuminanceThreshold: Double = 0.96

        private struct GraphicsState {
            var ctm: CGAffineTransform = .identity
            var fillLuminance: Double = 0.0
            var strokeLuminance: Double = 0.0
        }

        private let transformer: PageCoordTransformer
        private var stateStack: [GraphicsState] = []
        private var state = GraphicsState()

        private var pathStart: (Double, Double)?
        private var currentPoint: (Double, Double)?
        private var pendingLines: [((Double, Double), (Double, Double))] = []
        private var pendingSubpaths: [[((Double, Double), (Double, Double))]] = []
        private var activeSubpathIndex: Int?
        private var pendingRects: [[(Double, Double)]] = []

        private var seenSegments = Set<String>()
        var segments: [GeoSegment] = []

        init(transformer: PageCoordTransformer) {
            self.transformer = transformer
        }

        func pushState() {
            stateStack.append(state)
        }

        func popState() {
            if let last = stateStack.popLast() {
                state = last
            }
        }

        func concat(_ t: CGAffineTransform) {
            state.ctm = t.concatenating(state.ctm)
        }

        func setFillGray(_ gray: Double) {
            state.fillLuminance = gray
        }

        func setStrokeGray(_ gray: Double) {
            state.strokeLuminance = gray
        }

        func setFillRGB(r: Double, g: Double, b: Double) {
            state.fillLuminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        func setStrokeRGB(r: Double, g: Double, b: Double) {
            state.strokeLuminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        func setFillCMYK(c: Double, m: Double, y: Double, k: Double) {
            state.fillLuminance = Self.cmykLuminance(c: c, m: m, y: y, k: k)
        }

        func setStrokeCMYK(c: Double, m: Double, y: Double, k: Double) {
            state.strokeLuminance = Self.cmykLuminance(c: c, m: m, y: y, k: k)
        }

        private static func cmykLuminance(c: Double, m: Double, y: Double, k: Double) -> Double {
            let r = (1.0 - c) * (1.0 - k)
            let g = (1.0 - m) * (1.0 - k)
            let b = (1.0 - y) * (1.0 - k)
            return 0.2126 * r + 0.7152 * g + 0.0722 * b
        }

        private func transformPoint(_ p: CGPoint) -> (Double, Double) {
            let u = p.applying(state.ctm)
            return transformer.toTopDown(x: Double(u.x), y: Double(u.y))
        }

        func moveTo(_ p: CGPoint) {
            let pt = transformPoint(p)
            pathStart = pt
            currentPoint = pt
            pendingSubpaths.append([])
            activeSubpathIndex = pendingSubpaths.count - 1
        }

        func lineTo(_ p: CGPoint) {
            let next = transformPoint(p)
            if let prev = currentPoint {
                let seg = (prev, next)
                pendingLines.append(seg)
                if let idx = activeSubpathIndex {
                    pendingSubpaths[idx].append(seg)
                }
            }
            currentPoint = next
        }

        func curveTo(_ end: CGPoint) {
            currentPoint = transformPoint(end)
        }

        func closeSubpath() {
            guard let start = pathStart, let current = currentPoint else { return }
            if abs(start.0 - current.0) > 0.01 || abs(start.1 - current.1) > 0.01 {
                let seg = (current, start)
                pendingLines.append(seg)
                if let idx = activeSubpathIndex {
                    pendingSubpaths[idx].append(seg)
                }
            }
            currentPoint = start
        }

        func appendRect(_ rect: CGRect) {
            let p0 = transformPoint(CGPoint(x: rect.minX, y: rect.minY))
            let p1 = transformPoint(CGPoint(x: rect.maxX, y: rect.minY))
            let p2 = transformPoint(CGPoint(x: rect.maxX, y: rect.maxY))
            let p3 = transformPoint(CGPoint(x: rect.minX, y: rect.maxY))
            pendingRects.append([p0, p1, p2, p3])
            pathStart = p0
            currentPoint = p0
        }

        func strokePath(closeFirst: Bool = false) {
            if closeFirst { closeSubpath() }
            if state.strokeLuminance <= Self.whiteLuminanceThreshold {
                emitStrokedSegments()
            }
            clearPendingPath()
        }

        func fillPath() {
            if state.fillLuminance <= Self.whiteLuminanceThreshold {
                emitThinFilledRectCenterlines()
            }
            clearPendingPath()
        }

        func fillAndStrokePath(closeFirst: Bool = false) {
            if closeFirst { closeSubpath() }
            if state.fillLuminance <= Self.whiteLuminanceThreshold {
                emitThinFilledRectCenterlines()
            }
            if state.strokeLuminance <= Self.whiteLuminanceThreshold {
                emitStrokedSegments()
            }
            clearPendingPath()
        }

        func discardPath() {
            clearPendingPath()
        }

        private func emitStrokedSegments() {
            for (a, b) in pendingLines {
                addAxisAlignedSegment(ax: a.0, ay: a.1, bx: b.0, by: b.1)
            }
            for rect in pendingRects {
                for i in 0..<rect.count {
                    let a = rect[i]
                    let b = rect[(i + 1) % rect.count]
                    addAxisAlignedSegment(ax: a.0, ay: a.1, bx: b.0, by: b.1)
                }
            }
        }

        private func emitThinFilledRectCenterlines() {
            // 1. Explicit rectangle operators (`re`) — NEVER emit all 4 edges of large filled areas.
            for rect in pendingRects {
                let xs = rect.map(\.0)
                let ys = rect.map(\.1)
                guard let x0 = xs.min(), let x1 = xs.max(), let y0 = ys.min(), let y1 = ys.max() else { continue }
                maybeEmitThinRect(x0: x0, y0: y0, x1: x1, y1: y1)
            }

            // 2. Closed axis-aligned rectangular subpaths (handles Word / LibreOffice / Skia compound fills).
            for subpath in pendingSubpaths where (3...5).contains(subpath.count) {
                let allAxisAligned = subpath.allSatisfy { (a, b) in
                    abs(a.0 - b.0) <= Self.axisAlignTolerancePt ||
                        abs(a.1 - b.1) <= Self.axisAlignTolerancePt
                }
                guard allAxisAligned else { continue }
                var minX = Double.greatestFiniteMagnitude
                var maxX = -Double.greatestFiniteMagnitude
                var minY = Double.greatestFiniteMagnitude
                var maxY = -Double.greatestFiniteMagnitude
                for (a, b) in subpath {
                    minX = min(minX, min(a.0, b.0))
                    maxX = max(maxX, max(a.0, b.0))
                    minY = min(minY, min(a.1, b.1))
                    maxY = max(maxY, max(a.1, b.1))
                }
                maybeEmitThinRect(x0: minX, y0: minY, x1: maxX, y1: maxY)
            }
        }

        private func maybeEmitThinRect(x0: Double, y0: Double, x1: Double, y1: Double) {
            let w = x1 - x0
            let h = y1 - y0
            let thin = min(w, h)
            let span = max(w, h)
            guard thin <= Self.thinRectMaxThicknessPt && span >= Self.minFilledRectLengthPt else { return }
            if w < h {
                let cx = (x0 + x1) / 2.0
                addAxisAlignedSegment(ax: cx, ay: y0, bx: cx, by: y1)
            } else {
                let cy = (y0 + y1) / 2.0
                addAxisAlignedSegment(ax: x0, ay: cy, bx: x1, by: cy)
            }
        }

        private func addAxisAlignedSegment(ax: Double, ay: Double, bx: Double, by: Double) {
            let x0 = min(ax, bx)
            let x1 = max(ax, bx)
            let y0 = min(ay, by)
            let y1 = max(ay, by)
            let dx = x1 - x0
            let dy = y1 - y0

            let isVertical = dx <= Self.axisAlignTolerancePt && dy >= Self.minSegmentLengthPt
            let isHorizontal = dy <= Self.axisAlignTolerancePt && dx >= Self.minSegmentLengthPt
            guard isVertical || isHorizontal else { return }

            let rx0 = PDFKitGeometryExtractor.round2(x0)
            let ry0 = PDFKitGeometryExtractor.round2(y0)
            let rx1 = PDFKitGeometryExtractor.round2(x1)
            let ry1 = PDFKitGeometryExtractor.round2(y1)
            let key = "\(rx0),\(ry0),\(rx1),\(ry1)"
            if seenSegments.insert(key).inserted {
                segments.append(GeoSegment(x0: rx0, y0: ry0, x1: rx1, y1: ry1))
            }
        }

        private func clearPendingPath() {
            pendingLines.removeAll(keepingCapacity: true)
            pendingSubpaths.removeAll(keepingCapacity: true)
            activeSubpathIndex = nil
            pendingRects.removeAll(keepingCapacity: true)
            pathStart = nil
            currentPoint = nil
        }
    }

    private static func extractVectorSegments(from page: PDFPage, transformer: PageCoordTransformer) -> [GeoSegment] {
        guard let cgPage = page.pageRef,
              let table = CGPDFOperatorTableCreate() else {
            return []
        }

        let collector = SegmentCollector(transformer: transformer)
        let info = Unmanaged.passUnretained(collector).toOpaque()

        CGPDFOperatorTableSetCallback(table, "q") { _, info in
            guard let info else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().pushState()
        }
        CGPDFOperatorTableSetCallback(table, "Q") { _, info in
            guard let info else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().popState()
        }
        CGPDFOperatorTableSetCallback(table, "cm") { scanner, info in
            guard let info else { return }
            var f: CGPDFReal = 0, e: CGPDFReal = 0, d: CGPDFReal = 0
            var c: CGPDFReal = 0, b: CGPDFReal = 0, a: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &f),
                  CGPDFScannerPopNumber(scanner, &e),
                  CGPDFScannerPopNumber(scanner, &d),
                  CGPDFScannerPopNumber(scanner, &c),
                  CGPDFScannerPopNumber(scanner, &b),
                  CGPDFScannerPopNumber(scanner, &a) else { return }
            let t = CGAffineTransform(a: a, b: b, c: c, d: d, tx: e, ty: f)
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().concat(t)
        }
        // Color operators (fill and stroke) to filter near-white backgrounds and borders.
        CGPDFOperatorTableSetCallback(table, "g") { scanner, info in
            guard let info else { return }
            var gray: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &gray) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().setFillGray(Double(gray))
        }
        CGPDFOperatorTableSetCallback(table, "G") { scanner, info in
            guard let info else { return }
            var gray: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &gray) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().setStrokeGray(Double(gray))
        }
        CGPDFOperatorTableSetCallback(table, "rg") { scanner, info in
            guard let info else { return }
            var b: CGPDFReal = 0, g: CGPDFReal = 0, r: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &b),
                  CGPDFScannerPopNumber(scanner, &g),
                  CGPDFScannerPopNumber(scanner, &r) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().setFillRGB(r: Double(r), g: Double(g), b: Double(b))
        }
        CGPDFOperatorTableSetCallback(table, "RG") { scanner, info in
            guard let info else { return }
            var b: CGPDFReal = 0, g: CGPDFReal = 0, r: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &b),
                  CGPDFScannerPopNumber(scanner, &g),
                  CGPDFScannerPopNumber(scanner, &r) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().setStrokeRGB(r: Double(r), g: Double(g), b: Double(b))
        }
        CGPDFOperatorTableSetCallback(table, "k") { scanner, info in
            guard let info else { return }
            var k: CGPDFReal = 0, y: CGPDFReal = 0, m: CGPDFReal = 0, c: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &k),
                  CGPDFScannerPopNumber(scanner, &y),
                  CGPDFScannerPopNumber(scanner, &m),
                  CGPDFScannerPopNumber(scanner, &c) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().setFillCMYK(c: Double(c), m: Double(m), y: Double(y), k: Double(k))
        }
        CGPDFOperatorTableSetCallback(table, "K") { scanner, info in
            guard let info else { return }
            var k: CGPDFReal = 0, y: CGPDFReal = 0, m: CGPDFReal = 0, c: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &k),
                  CGPDFScannerPopNumber(scanner, &y),
                  CGPDFScannerPopNumber(scanner, &m),
                  CGPDFScannerPopNumber(scanner, &c) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().setStrokeCMYK(c: Double(c), m: Double(m), y: Double(y), k: Double(k))
        }
        // Generic colorspace color operators emitted by CoreGraphics / Quartz (`cs`/`CS` + `sc`/`scn`/`SC`/`SCN`).
        for op in ["sc", "scn"] {
            CGPDFOperatorTableSetCallback(table, op) { scanner, info in
                guard let info else { return }
                let collector = Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue()
                var reversed: [Double] = []
                var val: CGPDFReal = 0
                while reversed.count < 4 && CGPDFScannerPopNumber(scanner, &val) {
                    reversed.append(Double(val))
                }
                let comps = Array(reversed.reversed())
                switch comps.count {
                case 1: collector.setFillGray(comps[0])
                case 3: collector.setFillRGB(r: comps[0], g: comps[1], b: comps[2])
                case 4: collector.setFillCMYK(c: comps[0], m: comps[1], y: comps[2], k: comps[3])
                default: break
                }
            }
        }
        for op in ["SC", "SCN"] {
            CGPDFOperatorTableSetCallback(table, op) { scanner, info in
                guard let info else { return }
                let collector = Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue()
                var reversed: [Double] = []
                var val: CGPDFReal = 0
                while reversed.count < 4 && CGPDFScannerPopNumber(scanner, &val) {
                    reversed.append(Double(val))
                }
                let comps = Array(reversed.reversed())
                switch comps.count {
                case 1: collector.setStrokeGray(comps[0])
                case 3: collector.setStrokeRGB(r: comps[0], g: comps[1], b: comps[2])
                case 4: collector.setStrokeCMYK(c: comps[0], m: comps[1], y: comps[2], k: comps[3])
                default: break
                }
            }
        }
        // Path construction operators.
        CGPDFOperatorTableSetCallback(table, "m") { scanner, info in
            guard let info else { return }
            var y: CGPDFReal = 0, x: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &y),
                  CGPDFScannerPopNumber(scanner, &x) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().moveTo(CGPoint(x: x, y: y))
        }
        CGPDFOperatorTableSetCallback(table, "l") { scanner, info in
            guard let info else { return }
            var y: CGPDFReal = 0, x: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &y),
                  CGPDFScannerPopNumber(scanner, &x) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().lineTo(CGPoint(x: x, y: y))
        }
        CGPDFOperatorTableSetCallback(table, "c") { scanner, info in
            guard let info else { return }
            var y3: CGPDFReal = 0, x3: CGPDFReal = 0
            var y2: CGPDFReal = 0, x2: CGPDFReal = 0
            var y1: CGPDFReal = 0, x1: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &y3),
                  CGPDFScannerPopNumber(scanner, &x3),
                  CGPDFScannerPopNumber(scanner, &y2),
                  CGPDFScannerPopNumber(scanner, &x2),
                  CGPDFScannerPopNumber(scanner, &y1),
                  CGPDFScannerPopNumber(scanner, &x1) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().curveTo(CGPoint(x: x3, y: y3))
        }
        for op in ["v", "y"] {
            CGPDFOperatorTableSetCallback(table, op) { scanner, info in
                guard let info else { return }
                var y3: CGPDFReal = 0, x3: CGPDFReal = 0
                var y2: CGPDFReal = 0, x2: CGPDFReal = 0
                guard CGPDFScannerPopNumber(scanner, &y3),
                      CGPDFScannerPopNumber(scanner, &x3),
                      CGPDFScannerPopNumber(scanner, &y2),
                      CGPDFScannerPopNumber(scanner, &x2) else { return }
                Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().curveTo(CGPoint(x: x3, y: y3))
            }
        }
        CGPDFOperatorTableSetCallback(table, "h") { _, info in
            guard let info else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().closeSubpath()
        }
        CGPDFOperatorTableSetCallback(table, "re") { scanner, info in
            guard let info else { return }
            var h: CGPDFReal = 0, w: CGPDFReal = 0, y: CGPDFReal = 0, x: CGPDFReal = 0
            guard CGPDFScannerPopNumber(scanner, &h),
                  CGPDFScannerPopNumber(scanner, &w),
                  CGPDFScannerPopNumber(scanner, &y),
                  CGPDFScannerPopNumber(scanner, &x) else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().appendRect(CGRect(x: x, y: y, width: w, height: h))
        }
        // Path painting operators — keep stroke vs fill semantics distinct!
        CGPDFOperatorTableSetCallback(table, "S") { _, info in
            guard let info else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().strokePath(closeFirst: false)
        }
        CGPDFOperatorTableSetCallback(table, "s") { _, info in
            guard let info else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().strokePath(closeFirst: true)
        }
        for op in ["f", "F", "f*"] {
            CGPDFOperatorTableSetCallback(table, op) { _, info in
                guard let info else { return }
                Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().fillPath()
            }
        }
        for op in ["B", "B*"] {
            CGPDFOperatorTableSetCallback(table, op) { _, info in
                guard let info else { return }
                Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().fillAndStrokePath(closeFirst: false)
            }
        }
        for op in ["b", "b*"] {
            CGPDFOperatorTableSetCallback(table, op) { _, info in
                guard let info else { return }
                Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().fillAndStrokePath(closeFirst: true)
            }
        }
        CGPDFOperatorTableSetCallback(table, "n") { _, info in
            guard let info else { return }
            Unmanaged<SegmentCollector>.fromOpaque(info).takeUnretainedValue().discardPath()
        }

        let stream = CGPDFContentStreamCreateWithPage(cgPage)
        let scanner = CGPDFScannerCreate(stream, table, info)
        CGPDFScannerScan(scanner)
        CGPDFScannerRelease(scanner)
        CGPDFContentStreamRelease(stream)

        return collector.segments
    }
}
