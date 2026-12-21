"""Audit the motion section of a single render-layout dump. Times use uptime, not visible pixels."""
import argparse
import json
import math
from pathlib import Path


def analyze(text):
    prefix = "SUBHUB_RENDER_LAYOUT "
    records = [line.strip() for line in text.splitlines() if line.strip().startswith("SUBHUB_RENDER_LAYOUT")]
    if len(records) != 1 or not records[0].startswith(prefix):
        raise ValueError("Expected one successful render-layout dump")
    motion = json.loads(records[0][len(prefix):])["motion"]
    version = motion["schemaVersion"]
    keys = set("schemaVersion clock fields observedAtUptimeMs totalFrames rejectedFrames "
               "retainedFrames truncated frames".split())
    fields = "timeMs renderX renderY eventX eventY inputSequence".split()
    if version == 2:
        keys.update(("heldAnimationTicks", "layerRevision"))
        fields.extend(("drawStartMs", "layerRevision", "heldAnimationTicks"))
    if (type(version) is not int or version not in (1, 2) or set(motion) != keys
            or motion["clock"] != "render-evaluation-uptime-ms-not-photon-time"
            or motion["fields"] != fields):
        raise ValueError("Unsupported motion record")

    def count(value):
        return type(value) is int and value >= 0

    rows = motion["frames"]
    total = motion["totalFrames"]
    if (not all(count(motion[k]) for k in keys - {"clock", "fields", "frames", "truncated"})
            or not isinstance(rows, list) or not rows or motion["rejectedFrames"]
            or len(rows) != motion["retainedFrames"] or len(rows) != min(total, 256)
            or motion["truncated"] is not (total > len(rows))):
        raise ValueError("Incomplete motion history")
    for row in rows:
        if (not isinstance(row, list) or len(row) != len(fields) or not count(row[0])
                or not all(count(n) for n in row[5:])
                or not all(type(n) in (float, int) and math.isfinite(n) for n in row[1:5])):
            raise ValueError("Invalid motion sample")
    if version == 2:
        limits = [motion[k] for k in ("observedAtUptimeMs", "layerRevision", "heldAnimationTicks")]
        for column, limit in zip(zip(*(row[6:] for row in rows)), limits):
            if list(column) != sorted(column) or column[-1] > limit:
                raise ValueError("Inconsistent draw order or counter")
    return motion


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("layout", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(analyze(args.layout.read_text(encoding="utf-8-sig")), indent=2))
    except (ValueError, KeyError, TypeError, OverflowError, OSError) as exc:
        parser.exit(2, f"Incomplete render motion: {exc}\n")
