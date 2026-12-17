import unittest
from analyze_capture_spans import analyze


def span(stage, now, request=100):
    return f"prefix CAPTURE_SPAN stage={stage} requestAgeMs={now-request} id={request} uptimeMs={now}"


class CaptureSpanTest(unittest.TestCase):
    def full(self):
        return [span("accepted", 100), span("dispatch", 110), span("callback-success", 200),
                span("prepare-start", 205),
                "CAPTURE_PREPARE readbackUs=25000 id=100 hardwareReadback=true scaleUs=5000",
                span("prepare-end", 235), span("scene-begun", 238), span("callback-exit", 250)]

    def test_reordered_fields_and_complete_timeline(self):
        report = analyze(self.full())
        self.assertEqual(1, report["counts"]["sceneBegun"])
        self.assertEqual(90, report["timings"]["dispatchToCallbackMs"]["p50"])
        self.assertEqual(30, report["timings"]["prepareMs"]["p50"])
        self.assertEqual(25, report["timings"]["explicitReadbackMs"]["p50"])
        self.assertFalse(report["acceptanceEligible"])

    def test_staged_capture_can_publish_before_callback_exit(self):
        lines = self.full()
        lines[4] += " source=1344x2992 output=144x320"
        lines[6] = span("scene-staged", 238)
        report = analyze(lines + [span("fast-ready", 242), span("publication-tick", 249)])
        self.assertEqual({"completedCallbacks": 1, "sceneStaged": 1}, report["counts"])
        self.assertEqual(4, report["timings"]["stageToFastMs"]["p50"])
        self.assertEqual(149, report["timings"]["requestToTickMs"]["p50"])
        self.assertIsNone(report["timings"]["prepareToSceneMs"])
        for extra in (span("scene-begun", 238), span("fast-ready", 237)):
            self.assertEqual(1, analyze(lines + [extra])["counts"]["invalidRequests"])

    def test_platform_and_worker_delays_are_separate_for_each_outcome(self):
        report = analyze(self.full() + [span("callback-submitted", 195),
                         span("accepted", 300, 300), span("dispatch", 320, 300),
                         span("callback-submitted", 5320, 300), span("callback-failure-1", 5324, 300)])
        self.assertEqual({"completedCallbacks": 1, "sceneBegun": 1, "failedRequests": 1}, report["counts"])
        for name, value in [("dispatchToSubmissionMs", 85), ("callbackQueueMs", 5),
                            ("failureDispatchToSubmissionMs", 5000), ("failureQueueMs", 4)]:
            self.assertEqual(1, report["timings"][name]["count"])
            self.assertEqual(value, report["timings"][name]["p50"])
        self.assertIsNone(analyze(self.full())["timings"]["callbackQueueMs"])
        for time in (109, 201):
            invalid = analyze(self.full() + [span("callback-submitted", time)])
            self.assertEqual(1, invalid["counts"]["invalidRequests"])

    def test_ocr_preparation_is_optional_and_has_exactly_one_origin(self):
        reused = span("ocr-reused", 242)
        direct = span("ocr-independent", 243)
        self.assertEqual(1, analyze(self.full() + [reused])["counts"]["ocrReusedReadback"])
        text_only = [span("accepted", 100), span("dispatch", 110), span("callback-success", 200),
                     direct, span("callback-exit", 250)]
        self.assertEqual(1, analyze(text_only)["counts"]["ocrIndependentPreparation"])
        for extra in ([reused, direct], [reused, reused], [span("ocr-independent", 251)],
                      [span("ocr-reused", 230)], [span("ocr-other", 245)]):
            self.assertEqual(1, analyze(self.full() + extra)["counts"]["invalidRequests"])

    def test_motion_sample_requires_direct_window_and_preserves_absence(self):
        self.assertIsNone(analyze(self.full())["timings"]["motionSharedMs"])
        lines = self.full()
        lines[4] += " directWindow=true motionSharedUs=1525"
        self.assertEqual(1.525, analyze(lines)["timings"]["motionSharedMs"]["p50"])
        for bad in ("directWindow=false motionSharedUs=3", "motionSharedUs=1",
                    "directWindow=true motionSharedUs=-1", "directWindow=true motionSharedUs=bad"):
            lines[4] = self.full()[4] + " " + bad
            self.assertEqual(1, analyze(lines)["malformedRecords"])

    def test_direct_window_records_require_a_hardware_source(self):
        for flag, key in (("true", "directWindow"), ("false", "otherPreparation")):
            lines = self.full()
            lines[4] += f" directWindow={flag} source=1344x2992 output=144x320"
            self.assertEqual(1, analyze(lines)["counts"][key])
        for hardware, flag in (("false", "true"), ("true", "other")):
            lines = self.full()
            lines[4] = lines[4].replace("=true", "=" + hardware) + " directWindow=" + flag
            self.assertEqual(1, analyze(lines)["malformedRecords"])
        self.assertNotIn("directWindow", analyze(self.full())["counts"])

    def test_unknown_fields_are_visible(self):
        report = analyze(self.full() + [span("fast-ready", 255) + " future=1"])
        self.assertEqual(1, report["malformedRecords"])
        self.assertEqual(1, report["counts"]["invalidRequests"])
        self.assertIsNone(report["timings"]["prepareMs"])

    def test_missing_records_are_not_zero_latency(self):
        report = analyze([span("accepted", 100), span("dispatch", 110)])
        self.assertEqual(1, report["counts"]["partialRequests"])
        self.assertIsNone(report["timings"]["dispatchToCallbackMs"])

    def test_failed_capture_keeps_wait_age(self):
        report = analyze([span("accepted", 100), span("dispatch", 110),
                          span("callback-failure-1", 5200)])
        self.assertEqual(5100, report["timings"]["failureAgeMs"]["p50"])
        self.assertEqual(1, report["counts"]["failedRequests"])

    def test_orphan_exit_is_partial_not_complete(self):
        report = analyze([span("accepted", 100), span("callback-exit", 200)])
        self.assertEqual(1, report["counts"]["partialRequests"])
        self.assertNotIn("completedCallbacks", report["counts"])

    def test_failure_cannot_contain_preparation(self):
        report = analyze([span("accepted", 100), span("dispatch", 110),
                          span("prepare-start", 120), span("callback-failure-1", 150)])
        self.assertEqual(1, report["counts"]["invalidRequests"])

    def test_duplicate_and_inconsistent_timestamps_are_rejected(self):
        report = analyze(self.full() + [span("accepted", 100)])
        self.assertEqual(1, report["counts"]["invalidRequests"])
        report = analyze([span("accepted", 100), span("callback-exit", 99)])
        self.assertEqual(1, report["malformedRecords"])

    def test_out_of_order_stage_times_are_rejected(self):
        report = analyze([span("accepted", 100), span("dispatch", 200),
                          span("callback-success", 150), span("callback-exit", 250)])
        self.assertEqual(1, report["counts"]["invalidRequests"])

    def test_async_publication_stages_have_their_own_order(self):
        # Worker may finish before callback-exit; no false cross-thread total order.
        report = analyze(self.full() + [span("fast-ready", 239), span("geometry-ready", 245),
                         span("publication-post", 248), span("publication-main", 270),
                         span("publication-tick", 280)])
        self.assertEqual(0, report["malformedRecords"])
        self.assertEqual(1, report["counts"]["completedCallbacks"])
        self.assertEqual(22, report["timings"]["publicationQueueMs"]["p50"])
        self.assertEqual(10, report["timings"]["publicationMainToTickMs"]["p50"])
        self.assertEqual(6, report["timings"]["fastToGeometryMs"]["p50"])

    def test_bad_or_unknown_publication_stages_still_fail_closed(self):
        for extra in ([span("publication-post", 280), span("publication-main", 270)],
                      [span("future-publication", 270)]):
            report = analyze(self.full() + extra)
            self.assertEqual(1, report["counts"]["invalidRequests"])

    def test_markers_scope_and_require_unambiguous_order(self):
        report = analyze(["START", *self.full(), "END", span("accepted", 100)], "START", "END")
        self.assertEqual(1, report["counts"]["sceneBegun"])
        for lines in (["END", "START"], ["START", "START", "END"], ["START"]):
            with self.assertRaises(ValueError):
                analyze(lines, "START", "END")


if __name__ == "__main__":
    unittest.main()
