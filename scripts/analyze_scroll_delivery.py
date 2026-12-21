"""Audit one monotonic logcat swipe replay. A DRAW is a renderer log, not a pixel clock."""
import argparse
import json
import re
from collections import Counter, defaultdict
from pathlib import Path

from analyze_capture_spans import distribution

FIELDS = {
    "GESTURE_START": "index kind durationMs dx dy",
    "GESTURE_END": "index",
    "SCROLL_LOOKUP_GAP": "reason",
    "SCROLL_METADATA": ("schema sourceUptimeMs motionToken classKind offset max indices explicit "
                        "sourcePresent nodes ownerDepth ownerKind traversalFailed"),
    "SCROLL_LOOKUP": "v id status sourceUptimeMs receivedUptimeMs startedUptimeMs resolvedUptimeMs appliedUptimeMs callbackUs outstanding",
    "SCROLL_EVENT": ("id source gapMs eventAgeMs rawDx rawDy dx dy evidence adjustedPx amplified "
                     "sourceUptimeMs receivedUptimeMs surfaceToken surfaceConfidence surfaceCacheable "
                     "observedSurfaceConfidence surfaceDecision surfaceReuseAgeMs surfaceReuseCount "
                     "motionToken touchId touchActive sinceTouchStartMs documentEpoch"),
    "FRAME_MOTION": "dx dy applied afterAccessibilityMs",
    "INPUT": "seq source dx dy prediction predictionPeakMs",
    "DRAW": "seq inputToDrawMs drawClock inputToPresentationMs visual text viewportLead renderTickMs",
    "CAPTURE_SPAN": "id stage uptimeMs requestAgeMs",
}
LINE = re.compile(r"^\s*(\d+)\.(\d{3})\s+\d+\s+\d+\s+\w\s+"
                  r"(ScreenshotA11y|SubHubReplay|CensorMotion):\s+(\w+)\s+(.*)$")
LOST_CONSUMER = re.compile(
    r"^\s*(\d+)\.(\d{3})\s+(\d+)\s+\d+\s+E\s+ScreenCapture:\s+"
    r"ScreenCaptureListenerWrapper consumer not alive\.\s*$")
STATUS = {"queued", "released", "rejected", "expired", "failed", "applied", "reset", "stale"}


def require(ok, message):
    if not ok:
        raise ValueError(message)


def parse(lines):
    rows = defaultdict(list)
    raw = Counter()
    counted_inputs = None
    metadata = gap = None
    for line in lines:
        if re.search(r"\bScreenCapture:\s+ScreenCaptureListenerWrapper consumer not alive\b", line):
            raw["LOST_CONSUMER"] += 1
            lost = LOST_CONSUMER.fullmatch(line)
            require(lost, "Unsupported ScreenCapture listener record")
            rows["LOST_CONSUMER"].append((int(lost[1]) * 1000 + int(lost[2]), int(lost[3])))
            continue
        match = re.search(r"\b(ScreenshotA11y|SubHubReplay|CensorMotion):\s+(\w+)", line)
        if not match or match[2] not in FIELDS:
            continue
        tag = match[2]
        raw[tag] += 1
        record = LINE.fullmatch(line)
        require(record and record[4] == tag, f"Invalid monotonic {tag} record")
        tokens = record[5].split()
        fields = dict(token.split("=", 1) for token in tokens)
        expected = set(FIELDS[tag].split())
        if tag == "CAPTURE_SPAN":
            rows["capturePids"].append(int(line.split()[1]))
        if tag == "INPUT":
            counted = "visualCount" in fields or "textCount" in fields
            require(counted_inputs is None or counted_inputs == counted, "Mixed INPUT schemas")
            counted_inputs = counted
            if counted:
                for key in ("visualCount", "textCount"):
                    require(re.fullmatch(r"[0-9]+", fields.get(key, "")), "Invalid layer count")
                    expected.add(key)
        require(len(fields) == len(tokens) and set(fields) == expected,
                f"Unsupported {tag} schema")
        # A discontinuity retires the document instead of emitting SCROLL_EVENT.
        # Join only the serialized main-thread metadata / gap / completion sequence.
        if tag == "SCROLL_METADATA":
            require(fields["schema"] == "1" and gap is None, "Invalid scroll metadata sequence")
            metadata = (line.split()[1:3], fields["sourceUptimeMs"])
        elif tag == "SCROLL_LOOKUP_GAP" and fields["reason"] == "scroll-discontinuity":
            require(metadata and gap is None and metadata[0] == line.split()[1:3],
                    "Unbound discontinuity")
            gap = metadata
        elif tag == "SCROLL_EVENT":
            require(gap is None, "Unexpected motion after discontinuity")
            metadata = None
        elif tag == "SCROLL_LOOKUP" and fields["status"] == "applied":
            if gap is not None:
                require(gap == (line.split()[1:3], fields["sourceUptimeMs"]),
                        "Wrong discontinuity source")
                rows["discontinuities"].append(int(fields["id"]))
            metadata = gap = None
        rows[tag].append((int(record[1]) * 1000 + int(record[2]), fields))
    require(gap is None, "Incomplete discontinuity")
    require(raw and all(len(rows[tag]) == n for tag, n in raw.items()), "Incomplete trace")
    return rows, raw


def analyze(lines):
    rows, raw = parse(lines)
    swipes = []
    require(len(rows["GESTURE_START"]) == len(rows["GESTURE_END"]) > 0, "Missing swipe markers")
    for (a, start), (b, end) in zip(rows["GESTURE_START"], rows["GESTURE_END"]):
        require(start["kind"] == "swipe" and start["index"] == end["index"]
                and a < b and (not swipes or swipes[-1][1] <= a), "Unpaired swipe")
        swipes.append((a, b))

    lookup = defaultdict(set)
    clocks = {}
    applied = []
    discontinuities = set(rows.get("discontinuities", ()))
    last_completed = 0
    for _, item in rows["SCROLL_LOOKUP"]:
        key, status = int(item["id"]), item["status"]
        source, receipt = int(item["sourceUptimeMs"]), int(item["receivedUptimeMs"])
        require(item["v"] == "1" and key > 0 and status in STATUS and status not in lookup[key]
                and 0 < source <= receipt and clocks.setdefault(key, (source, receipt)) == (source, receipt),
                "Inconsistent lookup")
        lookup[key].add(status)
        if status in ("applied", "reset"):
            at = int(item["appliedUptimeMs"])
            require(receipt <= int(item["startedUptimeMs"]) <= int(item["resolvedUptimeMs"]) <= at
                    and key > last_completed, "Invalid application order")
            last_completed = key
            if status == "applied" and key not in discontinuities:
                applied.append((key, source, receipt, at))

    require(lookup and len(applied) == len(rows["SCROLL_EVENT"]), "Incomplete event join")
    outcomes = Counter()
    for key, states in lookup.items():
        require("released" in states and (("queued" in states) != ("rejected" in states)),
                "Missing admission or release")
        # A delayed recovery callback can mark an already expired lookup stale.
        result = next((s for s in ("rejected", "failed", "expired", "stale", "applied", "reset")
                       if s in states), "releasedOnly")
        require(("applied" not in states or result == "applied")
                and ("reset" not in states or result == "reset"), "Conflicting outcome")
        outcomes["discontinuity" if key in discontinuities else result] += 1

    steps = []
    for (_, source, receipt, at), (_, event) in zip(applied, rows["SCROLL_EVENT"]):
        require((source, receipt) == (int(event["sourceUptimeMs"]), int(event["receivedUptimeMs"])),
                "Scroll clocks do not match")
        if int(event["dx"]) or int(event["dy"]):
            steps.append((source, at, event["dx"], event["dy"]))
    # Worker-side frame admission and UI logging can race. Only compare order
    # within each stream. A reset can retire an admitted frame before its UI shift.
    frames = []
    for _, frame in rows["FRAME_MOTION"]:
        delta = int(frame["dx"]), int(frame["dy"])
        require(frame["applied"] in ("true", "false") and delta != (0, 0)
                and int(frame["afterAccessibilityMs"]) >= 0, "Invalid frame motion")
        if frame["applied"] == "true":
            frames.append(delta)
    available = iter(frames)
    event_steps = iter(steps)
    inputs, frame_inputs, layers = {}, {}, {}
    for stamp, motion in rows["INPUT"]:
        seq = int(motion["seq"])
        require(seq not in inputs and seq not in frame_inputs, "Duplicate motion sequence")
        if motion["source"] == "frame":
            delta = int(motion["dx"]), int(motion["dy"])
            require(delta in available, "Unmatched frame motion")
            frame_inputs[seq] = stamp
        else:
            require(motion["source"] == "event", "Unknown motion source")
            step = next(event_steps, None)
            require(step is not None, "Missing or mixed motion inputs")
            source, at, dx, dy = step
            require(stamp >= at and (dx, dy) == (motion["dx"], motion["dy"]), "Ambiguous motion input")
            inputs[seq] = (source, stamp)
        if "visualCount" in motion:
            visual, text = int(motion["visualCount"]), int(motion["textCount"])
            layers[seq] = ("both" if text else "visual") if visual else ("text" if text else "empty")
    require(len(inputs) == len(steps), "Missing or mixed motion inputs")
    drawn, frame_drawn = {}, {}
    for stamp, draw in rows["DRAW"]:
        seq = int(draw["seq"])
        origin = frame_inputs.get(seq) if seq in frame_inputs else inputs.get(seq, (None, None))[1]
        require(origin is not None and draw["drawClock"] == "uptime" and stamp >= origin,
                "Unknown draw origin")
        require(layers.get(seq) != "empty", "Draw attributed to empty input")
        target = frame_drawn if seq in frame_inputs else drawn
        target.setdefault(seq, stamp)

    dispatch = {}
    submissions = {}
    interruptions = []
    failures = []
    for (stamp, span), pid in zip(rows["CAPTURE_SPAN"], rows["capturePids"]):
        key, stage, now = int(span["id"]), span["stage"], int(span["uptimeMs"])
        require(now - key == int(span["requestAgeMs"]) >= 0, "Invalid capture clock")
        if key in submissions and stage.startswith("callback-"):
            require(submissions[key] <= now, "Callback precedes submission")
        if stage == "dispatch":
            require(key not in dispatch, "Repeated dispatch")
            require(all(owner != pid for _, _, owner in dispatch.values()), "Overlapping capture intervals")
            dispatch[key] = now, stamp, pid
        elif stage == "callback-submitted":
            require(key in dispatch and key not in submissions and dispatch[key][0] <= now
                    and dispatch[key][2] == pid, "Invalid submission")
            submissions[key] = now
        elif re.fullmatch(r"callback-failure-\d+", stage):
            require(key in dispatch, "Missing dispatch")
            start, logged, owner = dispatch.pop(key)
            require(owner == pid and start <= now and logged <= stamp, "Invalid failure interval")
            interruptions.append((start, now))
            submitted = submissions.get(key)
            # Framework errors have no request ID. Report temporal overlap only, using
            # logcat clocks on both ends. Missing logs cannot establish a healthy listener.
            losses = [at - logged for at, process in rows.get("LOST_CONSUMER", ())
                      if process == owner and logged <= at <= stamp]
            failures.append({
                "code": int(stage.rsplit("-", 1)[1]),
                "dispatchToSubmissionMs": None if submitted is None else submitted - start,
                "submissionToCallbackMs": None if submitted is None else now - submitted,
                "consumerLossLogOffsetsMs": losses or None,
            })
        elif stage == "callback-success":
            require(key in dispatch, "Missing dispatch")
            start, _, owner = dispatch.pop(key)
            require(owner == pid and start <= now, "Invalid success interval")
        else:
            require(stage in {"accepted", "prepare-start", "prepare-end", "scene-staged",
                              "scene-begun", "ocr-reused", "ocr-independent",
                              "callback-exit", "fast-ready", "geometry-ready",
                              "publication-post", "publication-main", "publication-tick"}, "Unknown capture stage")
    require(rows["CAPTURE_SPAN"] and not dispatch, "Capture intervals incomplete")

    groups = defaultdict(list)
    for a, b in swipes:
        group = "outsideFailure"
        for start, end in interruptions:
            if a < end and b > start:
                group = "insideFailure" if start <= a and b <= end else "crossingFailure"
                break
        seen = any(a <= inputs[seq][0] <= draw <= b for seq, draw in drawn.items())
        groups[group].append(seen)
    return {
        "raw": dict(raw), "parsed": {tag: len(rows[tag]) for tag in raw},
        "lookupOutcomes": dict(outcomes), "swipes": len(swipes),
        "staleDirectResets": sum(item["reason"] == "stale-direct-reset"
                                 for _, item in rows["SCROLL_LOOKUP_GAP"]),
        "directResets": sum(item["reason"] == "explicit-discontinuity"
                            for _, item in rows["SCROLL_LOOKUP_GAP"]),
        "swipesWithDraw": sum(sum(v) for v in groups.values()),
        "byCaptureInterval": {k: {"total": len(v), "withDraw": sum(v)} for k, v in groups.items()},
        "failedCaptureMs": [b - a for a, b in interruptions],
        "captureFailures": failures,
        "sourceToApplyMs": distribution(at - source for _, source, _, at in applied),
        "sourceToFirstDrawLogMs": distribution(t - inputs[i][0] for i, t in drawn.items()),
        "frameInputs": len(frame_inputs),
        "appliedFramesWithoutInput": len(frames) - len(frame_inputs),
        "frameInputsWithDraw": len(frame_drawn),
        "frameInputToOwnDrawLogMs": distribution(t - frame_inputs[i] for i, t in frame_drawn.items()),
        "inputsWithoutOwnDraw": len(inputs) - len(drawn),
        # Counts describe retained render lists. They do not prove on-screen intersection.
        "inputLayers": dict(Counter(layers[i] for i in inputs)) if layers else None,
        "populatedInputsWithoutOwnDraw": (sum(layers[i] != "empty" and i not in drawn for i in inputs) if layers else None),
        "inputToOwnDrawLogMs": distribution(t - inputs[i][1] for i, t in drawn.items()),
        "acceptanceEligible": False,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(analyze(args.trace.read_text(encoding="utf-8-sig").splitlines()), indent=2))
    except (ValueError, OSError) as exc:
        parser.exit(2, f"Incomplete scroll replay: {exc}\n")
