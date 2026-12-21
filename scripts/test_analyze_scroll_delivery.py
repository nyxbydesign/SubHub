import unittest

from analyze_scroll_delivery import analyze


def replay():
    lines = []

    def add(ms, payload, tag="ScreenshotA11y"):
        lines.append(f"  1.{ms:03} 101 103 I {tag}: {payload}")

    add(0, "CAPTURE_SPAN id=1000 stage=dispatch uptimeMs=1000 requestAgeMs=0")
    add(1, "GESTURE_START index=1 kind=swipe durationMs=260 dx=0 dy=-90", "SubHubReplay")
    for key, states in [(1, ["queued", "applied", "released"]),
                        (2, ["queued", "expired", "released", "stale"])]:
        for state in states:
            add(10, f"SCROLL_LOOKUP v=1 id={key} status={state} sourceUptimeMs=1003 "
                "receivedUptimeMs=1005 startedUptimeMs=1006 resolvedUptimeMs=1007 "
                "appliedUptimeMs=1008 callbackUs=10 outstanding=1")
    add(10, "SCROLL_EVENT id=1 source=accessibility gapMs=0 eventAgeMs=2 rawDx=0 rawDy=-30 "
        "dx=0 dy=-30 evidence=EXPLICIT adjustedPx=0 amplified=false sourceUptimeMs=1003 "
        "receivedUptimeMs=1005 surfaceToken=ab surfaceConfidence=0 surfaceCacheable=true "
        "observedSurfaceConfidence=0 surfaceDecision=REUSE_ACTIVE surfaceReuseAgeMs=-1 "
        "surfaceReuseCount=1 motionToken=cd touchId=0 touchActive=false sinceTouchStartMs=-1 documentEpoch=4")
    add(11, "INPUT seq=1 source=event dx=0 dy=-30 prediction=0,0 predictionPeakMs=32", "CensorMotion")
    add(30, "DRAW seq=1 inputToDrawMs=19 drawClock=uptime inputToPresentationMs=22 "
        "visual=0,-30 text=0,-30 viewportLead=0,0 renderTickMs=0", "CensorMotion")
    add(300, "GESTURE_END index=1", "SubHubReplay")
    add(400, "CAPTURE_SPAN id=1000 stage=callback-failure-1 uptimeMs=1400 requestAgeMs=400")
    return lines


class DeliveryTest(unittest.TestCase):
    def test_screenshot_draw_cannot_supply_an_event_draw(self):
        lines = [line.replace("predictionPeakMs=32", "predictionPeakMs=32 visualCount=0 textCount=1")
                 for line in replay() if "DRAW seq=" not in line]
        # The worker may log admission after the UI consumes its posted shift.
        lines[-2:-2] = [
            "  1.020 101 103 I CensorMotion: INPUT seq=2 source=frame dx=0 dy=31 "
            "prediction=0,0 predictionPeakMs=16 visualCount=1 textCount=0",
            "  1.021 101 104 I ScreenshotA11y: FRAME_MOTION dx=0 dy=31 applied=true afterAccessibilityMs=0",
            "  1.034 101 103 I CensorMotion: DRAW seq=2 inputToDrawMs=14 drawClock=uptime "
            "inputToPresentationMs=18 visual=0,1 text=0,1 viewportLead=0,0 renderTickMs=0",
        ]
        result = analyze(lines)
        self.assertEqual(result["raw"], result["parsed"])
        self.assertEqual(2, result["parsed"]["INPUT"])
        self.assertEqual(1, result["parsed"]["FRAME_MOTION"])
        self.assertEqual(1, result["frameInputsWithDraw"])
        self.assertEqual(14, result["frameInputToOwnDrawLogMs"]["p50"])
        self.assertEqual(0, result["swipesWithDraw"])
        self.assertEqual(1, result["populatedInputsWithoutOwnDraw"])
        self.assertEqual({"text": 1}, result["inputLayers"])
        for old, new in [("source=frame", "source=event"), ("source=frame", "source=unknown"),
                         ("applied=true", "applied=false"), ("seq=2", "seq=1"),
                         ("dy=31 applied", "dy=32 applied"), ("visualCount=1", "visualCount=0"),
                         ("afterAccessibilityMs=0", "afterAccessibilityMs=0 extra=1")]:
            with self.subTest(old=old, new=new), self.assertRaises(ValueError):
                analyze([line.replace(old, new) for line in lines])

    def test_retired_frame_has_no_input_or_swipe_credit(self):
        lines = replay() + [
            "  1.420 101 104 I ScreenshotA11y: FRAME_MOTION dx=0 dy=31 applied=true afterAccessibilityMs=8"]
        result = analyze(lines)
        self.assertEqual(1, result["appliedFramesWithoutInput"])
        self.assertEqual(0, result["frameInputs"])
        self.assertEqual(1, result["swipesWithDraw"])

    def test_queued_reset_owns_a_delivery_but_no_motion_or_provider_metadata(self):
        lines = replay()
        index = next(i for i, line in enumerate(lines) if "id=2 status=expired" in line)
        lines[index:index + 3] = [lines[index].replace("expired", "reset"), lines[index + 1]]
        report = analyze(lines)
        self.assertEqual(report["raw"], report["parsed"])
        self.assertEqual({"applied": 1, "reset": 1}, report["lookupOutcomes"])
        self.assertEqual(1, report["sourceToApplyMs"]["count"])
        with self.assertRaisesRegex(ValueError, "Conflicting outcome"):
            analyze(lines + [lines[index].replace("reset", "stale")])
        lines[index] = lines[index].replace("1008", "1006")
        with self.assertRaisesRegex(ValueError, "Invalid application order"):
            analyze(lines)

    def test_document_reset_completes_lookup_without_motion(self):
        lines = replay()
        index = next(i for i, line in enumerate(lines) if "id=2 status=expired" in line)
        prefix = "  1.010 101 103 I ScreenshotA11y: "
        lines[index:index + 3] = [
            prefix + "SCROLL_METADATA schema=1 sourceUptimeMs=1003 motionToken=cd classKind=0 "
            "offset=0,0 max=0,0 indices=-1,-1,-1 explicit=0,-19080 sourcePresent=true "
            "nodes=7 ownerDepth=-1 ownerKind=0 traversalFailed=false",
            prefix + "SCROLL_LOOKUP_GAP reason=scroll-discontinuity",
            lines[index].replace("expired", "applied"), lines[index + 1]]
        report = analyze(lines)
        self.assertEqual(report["raw"], report["parsed"])
        self.assertEqual({"applied": 1, "discontinuity": 1}, report["lookupOutcomes"])
        self.assertEqual(1, report["sourceToApplyMs"]["count"])
        with self.assertRaisesRegex(ValueError, "Incomplete event join"):
            analyze(lines[:index + 1] + lines[index + 2:])
        lines[index] = lines[index].replace("1003", "1004")
        with self.assertRaisesRegex(ValueError, "Wrong discontinuity source"):
            analyze(lines)

    def test_direct_reset_does_not_invent_a_lookup_or_motion(self):
        lines = replay()
        lines.append("  1.410 101 103 I ScreenshotA11y: SCROLL_LOOKUP_GAP reason=explicit-discontinuity")
        lines.append("  1.420 101 103 I ScreenshotA11y: SCROLL_LOOKUP_GAP reason=stale-direct-reset")
        report = analyze(lines)
        self.assertEqual(report["raw"], report["parsed"])
        self.assertEqual(1, report["directResets"])
        self.assertEqual(1, report["staleDirectResets"])
        self.assertEqual({"applied": 1, "expired": 1}, report["lookupOutcomes"])
        self.assertEqual(1, report["sourceToApplyMs"]["count"])

    def test_expiry_and_stale_share_one_outcome(self):
        report = analyze(replay())
        self.assertEqual(report["raw"], report["parsed"])
        self.assertEqual({"applied": 1, "expired": 1}, report["lookupOutcomes"])
        self.assertEqual(1, report["byCaptureInterval"]["insideFailure"]["withDraw"])
        self.assertEqual(27, report["sourceToFirstDrawLogMs"]["p50"])

    def test_listener_loss_uses_process_and_log_clock_not_callback_uptime(self):
        lines = replay()
        lines[0] = lines[0].replace("1.000", "1.002")
        lines.insert(-1, "  1.399 101 103 I ScreenshotA11y: CAPTURE_SPAN id=1000 "
                         "stage=callback-submitted uptimeMs=1390 requestAgeMs=390")
        lost = "  1.072 101 209 E ScreenCapture: ScreenCaptureListenerWrapper consumer not alive."
        lines += [lost, lost.replace("101", "202"), lost.replace("1.072", "1.420")]
        result = analyze(lines)
        self.assertEqual(result["raw"], result["parsed"])
        self.assertEqual(3, result["raw"]["LOST_CONSUMER"])
        self.assertEqual([{"code": 1, "dispatchToSubmissionMs": 390, "submissionToCallbackMs": 10,
                           "consumerLossLogOffsetsMs": [70]}], result["captureFailures"])
        with self.assertRaisesRegex(ValueError, "listener record"):
            analyze(lines + [lost + " extra"])
        with self.assertRaisesRegex(ValueError, "failure interval"):
            analyze([line.replace("101 103", "202 103") if "callback-failure" in line else line
                     for line in lines])

    def test_overlapping_requests_cannot_both_claim_one_listener_error(self):
        lines = replay()
        lines.insert(1, lines[0].replace("1.000", "1.001").replace("1000", "1001"))
        lines.insert(2, "  1.072 101 209 E ScreenCapture: ScreenCaptureListenerWrapper consumer not alive.")
        with self.assertRaisesRegex(ValueError, "Overlapping capture"):
            analyze(lines)

    def test_missing_platform_and_submission_evidence_remains_unknown(self):
        result = analyze(replay())
        self.assertEqual([{"code": 1, "dispatchToSubmissionMs": None, "submissionToCallbackMs": None,
                           "consumerLossLogOffsetsMs": None}], result["captureFailures"])

    def test_executor_submission_requires_a_matching_active_request(self):
        lines = replay()
        lines.insert(-1, "  1.398 101 103 I ScreenshotA11y: CAPTURE_SPAN id=1000 "
                         "stage=callback-submitted uptimeMs=1398 requestAgeMs=398")
        self.assertEqual([400], analyze(lines)["failedCaptureMs"])
        with self.assertRaises(ValueError):
            analyze(lines[:-1] + lines[-2:])

    def test_late_draw_does_not_count_inside_gesture(self):
        report = analyze([line.replace("1.030", "1.330").replace("callback-failure-1", "callback-success")
                          for line in replay()])
        self.assertEqual(0, report["swipesWithDraw"])
        self.assertEqual(1, report["byCaptureInterval"]["outsideFailure"]["total"])

    def test_layer_counts_distinguish_empty_text_and_legacy_inputs(self):
        self.assertIsNone(analyze(replay())["inputLayers"])
        for visual, text, label in ((0, 0, "empty"), (0, 1, "text"), (2, 0, "visual"), (1, 3, "both")):
            lines = [line.replace("predictionPeakMs=32",
                                  f"predictionPeakMs=32 visualCount={visual} textCount={text}")
                     for line in replay()]
            if label == "empty":
                with self.assertRaisesRegex(ValueError, "empty input"):
                    analyze(lines)
                lines = [line for line in lines if "DRAW seq=" not in line]
            report = analyze(lines)
            self.assertEqual({label: 1}, report["inputLayers"])
            self.assertEqual(0, report["populatedInputsWithoutOwnDraw"])
            self.assertEqual(report["raw"], report["parsed"])
            if label != "empty":
                self.assertEqual(19, report["inputToOwnDrawLogMs"]["p50"])
                self.assertEqual(1, analyze([line for line in lines if "DRAW seq=" not in line])
                                 ["populatedInputsWithoutOwnDraw"])

    def test_mixed_partial_or_invalid_counts_are_incomplete(self):
        original = next(line for line in replay() if "INPUT seq=" in line)
        for suffix in (" visualCount=0", " visualCount=-1 textCount=1", " textCount=0",
                       " visualCount=1 textCount=1 extra=2"):
            with self.assertRaises(ValueError):
                analyze([line + suffix if line == original else line for line in replay()])
        with self.assertRaisesRegex(ValueError, "Mixed INPUT schemas"):
            analyze(replay() + [original + " visualCount=0 textCount=0"])

    def test_ocr_preparation_records_preserve_motion_join(self):
        for stage in ("ocr-reused", "ocr-independent"):
            lines = [line.replace("callback-failure-1", "callback-success") for line in replay()]
            lines.append(f"  1.410 101 103 I ScreenshotA11y: CAPTURE_SPAN id=1000 stage={stage} "
                         "uptimeMs=1410 requestAgeMs=410")
            report = analyze(lines)
            self.assertEqual(3, report["parsed"]["CAPTURE_SPAN"])
            self.assertEqual(1, report["swipesWithDraw"])

    def test_bad_record_or_ambiguous_origin_fails(self):
        for before, after in [("DRAW seq=1", "DRAW seq=2"), ("seq=1", "seq=1 extra=2"),
                              ("status=released", "status=lost"), ("INPUT seq=1", "INPUT seq=2"),
                              ("stage=dispatch", "stage=unknown")]:
            with self.subTest(before=before), self.assertRaises(ValueError):
                analyze([line.replace(before, after) for line in replay()])
