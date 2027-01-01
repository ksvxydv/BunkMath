import BunkMathShared
@testable import BunkMath
import Foundation
import PDFKit
import UIKit
import XCTest

final class IOSScannerAndNotificationTests: XCTestCase {

    // MARK: - 1. PDFKitGeometryExtractor Top-Left Coordinate Extraction

    func testPDFKitGeometryExtractor_extractsTopLeftWordsFromRenderedPDF() throws {
        let pageBounds = CGRect(x: 0, y: 0, width: 612, height: 792)
        let renderer = UIGraphicsPDFRenderer(bounds: pageBounds)
        let pdfData = renderer.pdfData { ctx in
            ctx.beginPage()
            let font = UIFont.systemFont(ofSize: 12)
            let attrs: [NSAttributedString.Key: Any] = [.font: font, .foregroundColor: UIColor.black]

            // Draw header near the top and body row lower down (in top-left UIKit PDF context coords)
            ("09:00-10:00" as NSString).draw(at: CGPoint(x: 120, y: 60), withAttributes: attrs)
            ("MON" as NSString).draw(at: CGPoint(x: 40, y: 120), withAttributes: attrs)
            ("CS101" as NSString).draw(at: CGPoint(x: 120, y: 120), withAttributes: attrs)
            ("TUE" as NSString).draw(at: CGPoint(x: 40, y: 200), withAttributes: attrs)

            // Draw simple grid lines
            ctx.cgContext.setStrokeColor(UIColor.black.cgColor)
            ctx.cgContext.setLineWidth(1.0)
            ctx.cgContext.move(to: CGPoint(x: 30, y: 50))
            ctx.cgContext.addLine(to: CGPoint(x: 500, y: 50))
            ctx.cgContext.move(to: CGPoint(x: 30, y: 100))
            ctx.cgContext.addLine(to: CGPoint(x: 500, y: 100))
            ctx.cgContext.move(to: CGPoint(x: 30, y: 50))
            ctx.cgContext.addLine(to: CGPoint(x: 30, y: 260))
            ctx.cgContext.move(to: CGPoint(x: 100, y: 50))
            ctx.cgContext.addLine(to: CGPoint(x: 100, y: 260))
            ctx.cgContext.strokePath()
        }

        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("bunkmath-test-tt-\(UUID().uuidString).pdf")
        try pdfData.write(to: tempURL)
        defer { try? FileManager.default.removeItem(at: tempURL) }

        let outcome = PDFKitGeometryExtractor.extract(url: tempURL)
        guard case .success(let doc) = outcome else {
            return XCTFail("Expected PDF extraction success, got \(outcome)")
        }

        XCTAssertEqual(doc.pageCount, 1)
        let page = try XCTUnwrap(doc.pages.first)
        XCTAssertEqual(page.geometry.width, 612, accuracy: 1.0)
        XCTAssertEqual(page.geometry.height, 792, accuracy: 1.0)
        XCTAssertGreaterThanOrEqual(page.geometry.segments.count, 4, "Should extract vector grid lines")

        let headerWord = try XCTUnwrap(page.geometry.words.first { $0.text.contains("09:00") })
        let monWord = try XCTUnwrap(page.geometry.words.first { $0.text == "MON" })
        let tueWord = try XCTUnwrap(page.geometry.words.first { $0.text == "TUE" })

        // Verify top-left origin: header y0 < MON y0 < TUE y0
        XCTAssertLessThan(headerWord.y0, monWord.y0)
        XCTAssertLessThan(monWord.y0, tueWord.y0)
        XCTAssertLessThan(headerWord.y0, headerWord.y1)
        XCTAssertLessThan(headerWord.x0, headerWord.x1)
        XCTAssertGreaterThan(headerWord.y0, 0)
        XCTAssertLessThan(tueWord.y1, 792)

        // Ensure DeterministicTimetableParser consumes extracted geometry cleanly without throwing.
        _ = DeterministicTimetableParser.shared.parseCharts(
            pages: [page.geometry],
            selectedSection: nil,
            selectedBatch: nil,
            defaultLabUnits: 1
        )
    }

    // MARK: - 2. ScanDiagnosticExporter Redaction Guarantee

    func testScanDiagnosticExporter_containsValidRedactedJsonWithZeroPII() throws {
        let secretSubject = "QuantumCryptographyAlgorithms"
        let secretTeacher = "Dr.SecretFacultyName"
        let secretRoom = "SecretBunkerRoom404"

        let draft = ImportedSlotDraft(
            draftId: "slot_1",
            subjectDraftId: "subj_1",
            subjectName: secretSubject,
            componentType: .lecture,
            rawComponentType: "L",
            units: 1,
            hasExplicitUnitsOverride: false,
            dayOfWeek: 1,
            startTimeMinutes: 540,
            endTimeMinutes: 600,
            roomNumber: secretRoom,
            section: "SEC-A",
            batch: "A1",
            instructor: secretTeacher,
            confidence: .amber,
            flags: Set([ScanFlag.aiVisionParsed]),
            provenance: nil,
            isDuplicateOfExisting: false,
            isDuplicateInDraft: false,
            overlapWarning: nil,
            warningMessage: "Warning mentioning \(secretSubject)",
            isIncluded: true
        )

        let col = ColumnModel(
            index: 1,
            kind: .slot,
            startTime: "09:00",
            endTime: "10:00",
            startTimeMinutes: KotlinInt(int: 540),
            endTimeMinutes: KotlinInt(int: 600),
            x0: 100,
            x1: 200,
            headerText: "SECRET_HEADER_TIME_TEXT",
            warnings: []
        )

        let jsonString = ScanDiagnosticExporter.shared.exportJson(
            columns: [col],
            slots: [draft],
            subjectCount: 1,
            structuredWarnings: [],
            headerWarnings: [],
            isOfflinePdf: true,
            hasHeaderGapWarning: false
        )

        // Verify valid JSON structure
        let data = try XCTUnwrap(jsonString.data(using: .utf8))
        let object = try XCTUnwrap(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        XCTAssertEqual(object["redacted"] as? Bool, true)
        XCTAssertEqual(object["sourceMode"] as? String, "offline_pdf")

        // Verify zero unredacted subject/teacher/room/header strings
        XCTAssertFalse(jsonString.contains(secretSubject))
        XCTAssertFalse(jsonString.contains(secretTeacher))
        XCTAssertFalse(jsonString.contains(secretRoom))
        XCTAssertFalse(jsonString.contains("SECRET_HEADER_TIME_TEXT"))
        XCTAssertFalse(jsonString.contains("SEC-A"))
    }

    // MARK: - 3. IOSScannerClient Request Guardrails & AiTimetableValidator

    func testIOSScannerClient_byokHeaderOnlyAndPdfRejected() throws {
        // Minimal valid 1x1 PNG bytes
        let pngBase64 = makeMinimalPngBase64()
        let validImage = IOSFullImageInput(mimeType: "image/png", base64Data: pngBase64)

        let client = IOSScannerClient(
            byokKeyStore: InMemoryByokKeyStore(initialKey: "AIzaSecretTestKey123"),
            installIdProvider: { "inst_test_01" }
        )

        let geminiReq = try client.buildGeminiDirectRequest(
            images: [validImage],
            hint: "CS Sem 4",
            apiKey: "AIzaSecretTestKey123",
            model: IOSScannerClient.defaultPrimaryModel
        )

        // Key MUST be in x-goog-api-key header, NEVER in URL query string.
        XCTAssertEqual(geminiReq.value(forHTTPHeaderField: "x-goog-api-key"), "AIzaSecretTestKey123")
        XCTAssertFalse(geminiReq.url?.absoluteString.contains("AIzaSecretTestKey123") ?? true)
        XCTAssertNil(geminiReq.url?.query)

        // Worker v2 request checks
        let workerReq = try client.buildWorkerV2Request(images: [validImage])
        XCTAssertEqual(workerReq.url?.absoluteString, IOSScannerClient.defaultWorkerURL)
        XCTAssertEqual(workerReq.value(forHTTPHeaderField: "X-BunkMath-Client"), "bunkmath-ios")
        XCTAssertEqual(workerReq.value(forHTTPHeaderField: "X-BunkMath-Install-Id"), "inst_test_01")

        // Reject > 2 images
        XCTAssertThrowsError(
            try client.buildWorkerV2Request(images: [validImage, validImage, validImage])
        )

        // Reject raw PDF bytes even if declared as image/png
        let fakePdfBase64 = Data("%PDF-1.7 fake".utf8).base64EncodedString()
        XCTAssertThrowsError(
            try client.buildWorkerV2Request(images: [IOSFullImageInput(mimeType: "image/png", base64Data: fakePdfBase64)])
        )
        XCTAssertThrowsError(
            try client.buildWorkerV2Request(images: [IOSFullImageInput(mimeType: "application/pdf", base64Data: fakePdfBase64)])
        )
    }

    func testIOSScannerClient_validatesWorkerV2ResponseThroughAiTimetableValidator() throws {
        let json = """
        {
          "ok": true,
          "data": {
            "title": "Sem 4",
            "columns": [
              {"startMinutes": 540, "endMinutes": 600, "isLunch": false},
              {"startMinutes": 600, "endMinutes": 660, "isLunch": false}
            ],
            "subjects": [
              {"code": "CS201", "name": "Data Structures", "shortName": "DS"}
            ],
            "faculty": [
              {"key": "AK", "fullName": "Dr. A. Kumar"}
            ],
            "slots": [
              {
                "dayOfWeek": 1,
                "startMinutes": 540,
                "endMinutes": 600,
                "subjectName": "Data Structures",
                "subjectCode": "CS201",
                "componentType": "LAB",
                "room": "Room: Lab 3",
                "instructor": "AK",
                "batch": "B1",
                "rawText": "CS201 Lab",
                "confidenceHint": "HIGH"
              },
              {
                "dayOfWeek": 1,
                "startMinutes": 600,
                "endMinutes": 660,
                "subjectName": "Data Structures",
                "subjectCode": "CS201",
                "componentType": "LAB",
                "room": "Lab 3",
                "instructor": "AK",
                "batch": "B1",
                "rawText": "CS201 Lab",
                "confidenceHint": "HIGH"
              },
              {
                "dayOfWeek": 1,
                "startMinutes": 720,
                "endMinutes": 780,
                "subjectName": "Lunch Break",
                "componentType": "LECTURE",
                "rawText": "LUNCH"
              }
            ]
          },
          "meta": {
            "requestId": "req_123",
            "provider": "gemini-worker",
            "model": "gemini-3.8-flash",
            "degraded": false,
            "latencyMs": 450,
            "cached": true,
            "schemaVersion": 2
          }
        }
        """

        let outcome = IOSScannerClient.parseWorkerV2Response(
            statusCode: 200,
            data: Data(json.utf8),
            defaultLabUnits: 1
        )

        guard case .success(let scanResult, let meta) = outcome else {
            return XCTFail("Expected success outcome, got \(outcome)")
        }

        XCTAssertEqual(meta.provider, "gemini-worker")
        XCTAssertTrue(meta.cached)
        // Lunch should be dropped; consecutive identical lab hours should merge to 1 slot.
        XCTAssertEqual(scanResult.slots.count, 1)
        let mergedSlot = try XCTUnwrap(scanResult.slots.first)
        XCTAssertEqual(mergedSlot.startTime, "09:00")
        XCTAssertEqual(mergedSlot.endTime, "11:00")
        XCTAssertEqual(mergedSlot.room, "Lab 3")
        XCTAssertEqual(mergedSlot.instructor, "Dr. A. Kumar")
        // Non-negotiable safety invariant: AI Vision NEVER emits GREEN.
        XCTAssertNotEqual(mergedSlot.confidence, Confidence.green)
        XCTAssertEqual(mergedSlot.confidence, Confidence.amber)
        XCTAssertTrue(mergedSlot.flags.contains(ScanFlag.aiVisionParsed))
    }

    // MARK: - 4. Notification Planner & Interactive Action Handling

    func testNotificationPlanner_respectsSemesterHolidaysAnd64Cap() throws {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: "UTC"))

        // Monday 2026-12-21 08:00 UTC
        let now = try XCTUnwrap(calendar.date(from: DateComponents(year: 2026, month: 12, day: 21, hour: 8, minute: 0)))
        let todayEpoch = BunkMathDate.epochDay(from: now, calendar: calendar)

        let semester = IOSSemester(
            id: "sem_1",
            name: "Winter 2026",
            startDateEpochDay: todayEpoch,
            endDateEpochDay: todayEpoch + 4, // Only 5 days left in semester
            isActive: true
        )
        let subject = IOSSubject(id: "sub_1", semesterId: semester.id, name: "OS", colorArgb: 0xFF38BDF8)

        // Holiday on day +1 (Tuesday)
        let holiday = IOSHoliday(
            id: "hol_1",
            semesterId: semester.id,
            startDateEpochDay: todayEpoch + 1,
            endDateEpochDay: todayEpoch + 1,
            label: "Festival"
        )

        // 20 daily slots across Mon–Fri so without capping we'd exceed 64
        var slots: [IOSTimetableSlot] = []
        for day in 1...5 {
            for hourOffset in 0..<20 {
                let startMin = 9 * 60 + hourOffset * 30
                slots.append(
                    IOSTimetableSlot(
                        id: "slot_d\(day)_h\(hourOffset)",
                        subjectId: subject.id,
                        componentType: .lecture,
                        units: 1,
                        dayOfWeek: day,
                        startTimeMinutes: startMin,
                        endTimeMinutes: startMin + 25,
                        effectiveFromEpochDay: todayEpoch
                    )
                )
            }
        }

        let planned = NotificationSchedulePlanner.plan(
            semester: semester,
            subjects: [subject],
            slots: slots,
            holidays: [holiday],
            now: now,
            calendar: calendar,
            horizonDays: 7
        )

        // Hard iOS 64-notification cap
        XCTAssertEqual(planned.count, 64)
        // None on holiday (todayEpoch + 1)
        XCTAssertFalse(planned.contains { $0.epochDay == todayEpoch + 1 })
        // None outside semester bounds
        XCTAssertTrue(planned.allSatisfy { semester.containsEpochDay($0.epochDay) })
        // All strictly in the future
        XCTAssertTrue(planned.allSatisfy { $0.fireDate > now })
    }

    func testNotificationActionHandler_marksExactSlotAndPostsRetryOnFailure() throws {
        let db = try BunkMathDatabase.inMemory()
        let repo = BunkMathRepository(database: db)

        let semester = IOSSemester(
            id: "sem_1",
            name: "Spring",
            startDateEpochDay: 20_000,
            endDateEpochDay: 20_120,
            isActive: true
        )
        let subject = IOSSubject(id: "sub_1", semesterId: semester.id, name: "Networks", colorArgb: 0xFF6366F1)
        let slot = IOSTimetableSlot(
            id: "slot_net_mon",
            subjectId: subject.id,
            componentType: .lecture,
            units: 1,
            dayOfWeek: 1,
            startTimeMinutes: 540,
            endTimeMinutes: 600,
            effectiveFromEpochDay: 20_000
        )
        try repo.upsertSemester(semester)
        try repo.upsertSubject(subject)
        try repo.upsertSlot(slot)

        final class RetryBox: @unchecked Sendable {
            var posted: [(String, String)] = []
        }
        let retryBox = RetryBox()
        let manager = IOSNotificationManager(
            repository: repo,
            retryPoster: { title, body, _ in
                retryBox.posted.append((title, body))
            }
        )

        let payload: [AnyHashable: Any] = [
            IOSNotificationManager.userInfoSlotId: slot.id,
            IOSNotificationManager.userInfoSubjectId: subject.id,
            IOSNotificationManager.userInfoSubjectName: subject.name,
            IOSNotificationManager.userInfoComponentType: IOSComponentType.lecture.rawValue,
            IOSNotificationManager.userInfoUnits: 1,
            IOSNotificationManager.userInfoEpochDay: NSNumber(value: Int64(20_005)),
        ]

        // MARK_PRESENT
        let presentOutcome = manager.handleAction(
            actionIdentifier: IOSNotificationManager.actionMarkPresent,
            userInfo: payload
        )
        XCTAssertEqual(presentOutcome, .saved(.present, slotId: slot.id, epochDay: 20_005))
        let savedRecord = try XCTUnwrap(try repo.getRecord(slotId: slot.id, dateEpochDay: 20_005))
        XCTAssertEqual(savedRecord.status, .present)

        // MARK_CANCELLED overwrites cleanly
        let cancelOutcome = manager.handleAction(
            actionIdentifier: IOSNotificationManager.actionMarkCancelled,
            userInfo: payload
        )
        XCTAssertEqual(cancelOutcome, .saved(.cancelled, slotId: slot.id, epochDay: 20_005))
        XCTAssertEqual(try repo.getRecord(slotId: slot.id, dateEpochDay: 20_005)?.status, .cancelled)
        XCTAssertTrue(retryBox.posted.isEmpty)

        // Corrupted payload triggers retry notification
        let failOutcome = manager.handleAction(
            actionIdentifier: IOSNotificationManager.actionMarkAbsent,
            userInfo: [IOSNotificationManager.userInfoSubjectName: "Networks"]
        )
        if case .failed = failOutcome {
            XCTAssertEqual(retryBox.posted.count, 1)
            XCTAssertEqual(retryBox.posted[0].1, "Couldn't save — open BunkMath to mark")
        } else {
            XCTFail("Expected failure outcome on missing payload fields")
        }
    }

    func testIOSScannerClient_decodesMultiSectionWorkerV2ResponseWithoutCrossSectionOverlaps() throws {
        let json = """
        {
          "ok": true,
          "data": {
            "title": "NIT Bhopal 1st Year",
            "sections": ["Section A", "Section B", "Section C"],
            "columns": [
              {"startMinutes": 540, "endMinutes": 595, "isLunch": false},
              {"startMinutes": 780, "endMinutes": 870, "isLunch": true}
            ],
            "subjects": [
              {"name": "CP-Lab"},
              {"name": "Maths 1"},
              {"name": "PHE"}
            ],
            "faculty": [],
            "slots": [
              {
                "dayOfWeek": 1,
                "startMinutes": 540,
                "endMinutes": 655,
                "subjectName": "CP-Lab",
                "componentType": "LAB",
                "room": "Lecture Hall-1",
                "section": "Section A",
                "rawText": "CP-Lab",
                "confidenceHint": "HIGH"
              },
              {
                "dayOfWeek": 1,
                "startMinutes": 540,
                "endMinutes": 595,
                "subjectName": "Maths 1",
                "componentType": "LECTURE",
                "room": "Lecture Hall-1",
                "section": "Section B",
                "rawText": "Maths 1",
                "confidenceHint": "HIGH"
              },
              {
                "dayOfWeek": 2,
                "startMinutes": 930,
                "endMinutes": 1050,
                "subjectName": "PHE",
                "componentType": "LECTURE",
                "section": "Section C",
                "rawText": "3:30-5:30PM; PHE for Section C,D & E",
                "confidenceHint": "HIGH"
              }
            ]
          },
          "meta": {
            "requestId": "req_multi",
            "provider": "gemini-worker",
            "model": "gemini-3.8-flash",
            "degraded": false,
            "latencyMs": 320,
            "cached": false,
            "schemaVersion": 2
          }
        }
        """

        let outcome = IOSScannerClient.parseWorkerV2Response(
            statusCode: 200,
            data: Data(json.utf8),
            defaultLabUnits: 1
        )
        guard case .success(let scanResult, _) = outcome else {
            return XCTFail("Expected success outcome, got \(outcome)")
        }

        XCTAssertFalse(scanResult.metadata.isSingleSection)
        XCTAssertEqual(scanResult.sections.map(\.label), ["Section A", "Section B", "Section C"])
        XCTAssertEqual(scanResult.slots.count, 3)
        XCTAssertTrue(scanResult.slots.allSatisfy { $0.confidence == .amber })
        XCTAssertTrue(scanResult.slots.allSatisfy { !$0.flags.contains(ScanFlag.timeOverlap) })
        XCTAssertEqual(scanResult.slots.first { $0.subjectName == "CP-Lab" }?.section, "Section A")
        XCTAssertEqual(scanResult.slots.first { $0.subjectName == "PHE" }?.section, "Section C")
    }

    func testPDFKitGeometryExtractor_ignoresLargeFilledBackgroundRectAndCapturesThinFilledBorders() throws {
        let pageBounds = CGRect(x: 0, y: 0, width: 612, height: 792)
        let renderer = UIGraphicsPDFRenderer(bounds: pageBounds)
        let pdfData = renderer.pdfData { ctx in
            ctx.beginPage()
            let cg = ctx.cgContext

            // 1. Full-page white filled background (must NOT emit 4 phantom page-edge segments!)
            cg.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
            cg.fill(pageBounds)

            // 2. Large tinted header rectangle fill (must NOT emit 4 border segments!)
            cg.setFillColor(red: 0.85, green: 0.90, blue: 0.98, alpha: 1)
            cg.fill(CGRect(x: 40, y: 40, width: 520, height: 36))

            // 3. White stroked rectangle (must NOT emit segments!)
            cg.setStrokeColor(red: 1, green: 1, blue: 1, alpha: 1)
            cg.setLineWidth(1.0)
            cg.stroke(CGRect(x: 10, y: 10, width: 590, height: 770))

            // 4. Thin filled vertical ruling bar (`re f`, 1.5 pt thick, 200 pt tall) -> MUST emit centerline
            cg.setFillColor(red: 0, green: 0, blue: 0, alpha: 1)
            cg.fill(CGRect(x: 100, y: 80, width: 1.5, height: 200))

            // 5. Thin filled horizontal ruling bar drawn as polygon (`m l l l h f`, 1.5 pt thick) -> MUST emit centerline
            cg.beginPath()
            cg.move(to: CGPoint(x: 40, y: 120))
            cg.addLine(to: CGPoint(x: 500, y: 120))
            cg.addLine(to: CGPoint(x: 500, y: 121.5))
            cg.addLine(to: CGPoint(x: 40, y: 121.5))
            cg.closePath()
            cg.fillPath()
        }

        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("bunkmath-test-fill-\(UUID().uuidString).pdf")
        try pdfData.write(to: tempURL)
        defer { try? FileManager.default.removeItem(at: tempURL) }

        guard case .success(let doc) = PDFKitGeometryExtractor.extract(url: tempURL),
              let page = doc.pages.first else {
            return XCTFail("Expected PDF extraction success")
        }

        let segs = page.geometry.segments
        XCTAssertEqual(segs.count, 2, "Expected strictly the 2 thin filled ruling bars, got \(segs)")
        XCTAssertTrue(segs.contains { abs($0.x0 - $0.x1) < 0.1 && abs($0.x0 - 100.75) < 0.5 })
        XCTAssertTrue(segs.contains { abs($0.y0 - $0.y1) < 0.1 && abs($0.y0 - 120.75) < 0.5 })
    }

    func testVisionCellOcrSource_dispatchesCompletionAsynchronouslyOffCallerStack() {
        let w: Int32 = 40
        let h: Int32 = 20
        let luma = KotlinByteArray(size: w * h) { _ in KotlinByte(value: -1) }
        let crop = GrayscaleImage(width: w, height: h, luma: luma)
        let source = VisionCellOcrSource()

        let expectation = expectation(description: "Async OCR completion")
        let lock = NSLock()
        var returnedBeforeCallback = false
        var didReturn = false

        source.recognizeCrop(crop: crop, upscaleFactor: 1, paddingPx: 4) { result, error in
            lock.lock()
            returnedBeforeCallback = didReturn
            lock.unlock()
            XCTAssertNil(error)
            XCTAssertNotNil(result)
            expectation.fulfill()
        }

        lock.lock()
        didReturn = true
        lock.unlock()

        wait(for: [expectation], timeout: 10.0)
        XCTAssertTrue(returnedBeforeCallback, "recognizeCrop must invoke completionHandler asynchronously to prevent Kotlin/Native stack overflow")
    }

    // MARK: - 5. TimetableImportViewModel Multi-Section State & Banner Hygiene

    @MainActor
    func testTimetableImportViewModel_multiSectionAwaitingSelectionKeepsHealthyParseHealthAndConsistentCharts() async throws {
        // Build a synthetic 2-page PDF with two independent multi-section charts:
        // Page 1 (Chart 1): sections CSA, CSB
        // Page 2 (Chart 2): sections CSD, CSE
        let pageBounds = CGRect(x: 0, y: 0, width: 842, height: 596)
        let renderer = UIGraphicsPDFRenderer(bounds: pageBounds)
        let pdfData = renderer.pdfData { ctx in
            let headerFont = UIFont.boldSystemFont(ofSize: 7.5)
            let bodyFont = UIFont.systemFont(ofSize: 7)
            let headerAttrs: [NSAttributedString.Key: Any] = [.font: headerFont, .foregroundColor: UIColor.black]
            let bodyAttrs: [NSAttributedString.Key: Any] = [.font: bodyFont, .foregroundColor: UIColor.black]

            let headers = [
                "08:00-09:00", "09:00-10:00", "10:00-11:00",
                "11:00-12:00", "12:00-13:00", "13:00-14:00", "14:00-15:00",
            ]
            let colXs: [CGFloat] = [80, 175, 270, 365, 460, 555, 650, 745]

            func drawChart(sec1: String, sec2: String, code1: String, code2: String, title: String) {
                ctx.beginPage()
                (title as NSString).draw(at: CGPoint(x: 20, y: 20), withAttributes: headerAttrs)

                let cg = ctx.cgContext
                cg.setStrokeColor(red: 0, green: 0, blue: 0, alpha: 1)
                cg.setLineWidth(1.0)
                let topY: CGFloat = 60
                let headerBottomY: CGFloat = 95
                let row1BottomY: CGFloat = 175
                let row2BottomY: CGFloat = 255
                for x in ([CGFloat(20)] + colXs) {
                    cg.move(to: CGPoint(x: x, y: topY))
                    cg.addLine(to: CGPoint(x: x, y: row2BottomY))
                }
                for y in [topY, headerBottomY, row1BottomY, row2BottomY] {
                    cg.move(to: CGPoint(x: 20, y: y))
                    cg.addLine(to: CGPoint(x: colXs.last!, y: y))
                }
                cg.strokePath()

                for (i, h) in headers.enumerated() {
                    (h as NSString).draw(at: CGPoint(x: colXs[i] + 6, y: 70), withAttributes: headerAttrs)
                }
                ("Lunch" as NSString).draw(at: CGPoint(x: colXs[4] + 18, y: 120), withAttributes: headerAttrs)

                ("Monday" as NSString).draw(at: CGPoint(x: 26, y: 125), withAttributes: headerAttrs)
                ("\(code1)(L) \(sec1) GS1" as NSString).draw(at: CGPoint(x: colXs[0] + 4, y: 108), withAttributes: bodyAttrs)
                ("\(code2)(L) \(sec2) GS2" as NSString).draw(at: CGPoint(x: colXs[0] + 4, y: 138), withAttributes: bodyAttrs)
                ("\(code1)(T) \(sec1) GS1" as NSString).draw(at: CGPoint(x: colXs[1] + 4, y: 108), withAttributes: bodyAttrs)
                ("\(code2)(T) \(sec2) GS2" as NSString).draw(at: CGPoint(x: colXs[1] + 4, y: 138), withAttributes: bodyAttrs)

                ("Tuesday" as NSString).draw(at: CGPoint(x: 26, y: 205), withAttributes: headerAttrs)
                ("\(code1)(L) \(sec1) GS1" as NSString).draw(at: CGPoint(x: colXs[2] + 4, y: 188), withAttributes: bodyAttrs)
                ("\(code2)(L) \(sec2) GS2" as NSString).draw(at: CGPoint(x: colXs[2] + 4, y: 218), withAttributes: bodyAttrs)

                ("\(code1) = Subject One (2L,1T)" as NSString).draw(at: CGPoint(x: 20, y: 290), withAttributes: bodyAttrs)
                ("\(code2) = Subject Two (2L,1T)" as NSString).draw(at: CGPoint(x: 20, y: 310), withAttributes: bodyAttrs)
            }

            drawChart(sec1: "CSA", sec2: "CSB", code1: "CSN13101", code2: "CSN13102", title: "Chart 1 (CSA, CSB)")
            drawChart(sec1: "CSD", sec2: "CSF", code1: "CSN13201", code2: "CSN13202", title: "Chart 2 (CSD, CSF)")
        }

        let tempURL = FileManager.default.temporaryDirectory
            .appendingPathComponent("bunkmath-multisec-\(UUID().uuidString).pdf")
        try pdfData.write(to: tempURL)
        defer { try? FileManager.default.removeItem(at: tempURL) }

        let suiteName = "io.github.ksvxydv.bunkmath.vmtests.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { UserDefaults(suiteName: suiteName)?.removePersistentDomain(forName: suiteName) }
        let store = try BunkMathStore.makeInMemory(defaults: defaults)
        let vm = TimetableImportViewModel()

        vm.scanPDF(url: tempURL, store: store)
        for _ in 0..<50 {
            if case .review = vm.phase { break }
            try await Task.sleep(nanoseconds: 100_000_000)
        }
        XCTAssertEqual(vm.phase, .review)
        XCTAssertEqual(vm.charts.count, 2)

        // Bug #1 + #3: On initial load of Chart 1 (`All Sections`), slots are intentionally hidden,
        // parseHealth evaluates the unfiltered chart (NOT 0 slots), and AI Vision escalation is suppressed.
        XCTAssertNil(vm.selectedSection)
        XCTAssertEqual(vm.availableSections, ["CSA", "CSB"])
        XCTAssertTrue(vm.slots.isEmpty)
        XCTAssertTrue(vm.isAwaitingSectionSelection)
        XCTAssertFalse(vm.shouldSuggestAiVision)
        XCTAssertGreaterThan(vm.parseHealth.score, 0.5)
        XCTAssertNotEqual(vm.parseHealth.reason, "No classes could be extracted automatically.")

        // Pick CSA on Chart 1 — must NOT poison Chart 2 or Chart 1's cached unfiltered data.
        vm.applySectionOrBatchFilter(section: "CSA", batch: nil, store: store)
        XCTAssertEqual(vm.selectedSection, "CSA")
        XCTAssertFalse(vm.slots.isEmpty)
        XCTAssertTrue(vm.slots.allSatisfy { $0.section == "CSA" })

        // Simulate failed AI Vision banner + scope notice.
        vm.errorBanner = "Gemini output did not finish cleanly (MAX_TOKENS)."
        vm.aiVisionScopeNotice = "AI Vision scanned only page 1 of 2 PDF pages."

        // Switching to Chart 2 must clear stale AI Vision banners AND show consistent awaiting-section state.
        vm.selectChart(index: 1, store: store)
        XCTAssertNil(vm.errorBanner)
        XCTAssertNil(vm.aiVisionScopeNotice)
        XCTAssertNil(vm.selectedSection)
        XCTAssertEqual(vm.availableSections, ["CSD", "CSF"])
        XCTAssertTrue(vm.slots.isEmpty)
        XCTAssertTrue(vm.isAwaitingSectionSelection)
        XCTAssertFalse(vm.shouldSuggestAiVision)
        XCTAssertGreaterThan(vm.parseHealth.score, 0.5)

        // Picking CSD on Chart 2 must return CSD slots (not empty due to prior CSA filter!).
        vm.applySectionOrBatchFilter(section: "CSD", batch: nil, store: store)
        XCTAssertFalse(vm.slots.isEmpty)
        XCTAssertTrue(vm.slots.allSatisfy { $0.section == "CSD" })

        // Switching back to Chart 1 must reset to All Sections with 0 displayed slots (no stale CSA leak!).
        vm.selectChart(index: 0, store: store)
        XCTAssertNil(vm.selectedSection)
        XCTAssertTrue(vm.slots.isEmpty)
        XCTAssertTrue(vm.isAwaitingSectionSelection)
        XCTAssertFalse(vm.shouldSuggestAiVision)

        // Dismiss helpers clear banners directly.
        vm.errorBanner = "Test error"
        vm.aiVisionScopeNotice = "Test notice"
        vm.dismissErrorBanner()
        vm.dismissAiVisionScopeNotice()
        XCTAssertNil(vm.errorBanner)
        XCTAssertNil(vm.aiVisionScopeNotice)
    }

    // MARK: - Helpers

    private func makeMinimalPngBase64() -> String {
        let renderer = UIGraphicsImageRenderer(size: CGSize(width: 2, height: 2))
        let img = renderer.image { ctx in
            UIColor.white.setFill()
            ctx.fill(CGRect(x: 0, y: 0, width: 2, height: 2))
        }
        return img.pngData()?.base64EncodedString() ?? ""
    }
}
