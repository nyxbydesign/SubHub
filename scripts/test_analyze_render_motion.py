import json
import unittest

from analyze_render_motion import analyze


def fixture(version=2):
    fields = "timeMs renderX renderY eventX eventY inputSequence".split()
    record = dict(schemaVersion=version, clock="render-evaluation-uptime-ms-not-photon-time",
                  fields=fields, observedAtUptimeMs=118, totalFrames=2, retainedFrames=2,
                  rejectedFrames=0, truncated=False, frames=[[127, 0, -40, 0, -30, 7],
                                                             [140, 0, -40, 0, -30, 7]])
    if version == 2:
        fields.extend(("drawStartMs", "layerRevision", "heldAnimationTicks"))
        record.update(layerRevision=1, heldAnimationTicks=2)
        record["frames"][0].extend((100, 1, 0))
        record["frames"][1].extend((116, 1, 1))
    return record


def parse(record):
    return analyze("    SUBHUB_RENDER_LAYOUT " + json.dumps({"motion": record}))


class RenderMotionTest(unittest.TestCase):
    def test_draw_time_is_independent_of_future_evaluation_and_pending_holds(self):
        for version in (1, 2):
            record = fixture(version)
            self.assertEqual(record, parse(record))

    def test_incomplete_or_unknown_history_fails(self):
        for change in (dict(schemaVersion=3), dict(extra=0), dict(rejectedFrames=1),
                       dict(totalFrames=3), dict(frames=[]), dict(layerRevision=0),
                       dict(heldAnimationTicks=0), dict(observedAtUptimeMs=115),
                       dict(frames=fixture(1)["frames"]), dict(frames=fixture()["frames"][::-1])):
            with self.subTest(change=change), self.assertRaises(ValueError):
                parse(dict(fixture(), **change))
