#!/usr/bin/env python3
"""Classify the full Git tree change before running Android CI or a dev release."""

import argparse
import re
import subprocess


SHA = re.compile(r"[0-9a-f]{40}")
DOC_FILES = {b"AGENTS.md", b"CHANGELOG.md", b"LICENSE", b"README.md"}
TOOL_ROOTS = {b".github", b"scripts", b"tools", b"training"}
FILE_MODES = {b"000000", b"100644", b"100755"}


def git(*args: str) -> bytes:
    return subprocess.check_output(["git", *args], stderr=subprocess.DEVNULL)


def classify_diff(diff: bytes) -> str:
    if not diff:
        return "docs"
    records = diff.split(b"\0")
    if records.pop() != b"" or len(records) % 2:
        return "android"

    scope = "docs"
    for metadata, path in zip(records[::2], records[1::2]):
        fields = metadata.split()
        if (len(fields) != 5 or not fields[0].startswith(b":")
                or fields[0][1:] not in FILE_MODES or fields[1] not in FILE_MODES
                or fields[4] not in {b"A", b"D", b"M"}):
            return "android"
        root, separator, _ = path.partition(b"/")
        if path in DOC_FILES or (root == b"docs" and separator):
            continue
        if path == b".gitignore" or (root in TOOL_ROOTS and separator):
            scope = "tooling"
            continue
        return "android"
    return scope


def classify_range(event: str, previous: str, head: str) -> str:
    if (event not in {"pull_request", "dev_push"}
            or not SHA.fullmatch(previous) or not SHA.fullmatch(head)
            or previous == "0" * 40 or head == "0" * 40):
        return "android"
    try:
        if git("rev-parse", "--verify", "HEAD^{commit}").strip() != head.encode("ascii"):
            return "android"
        if event == "pull_request":
            # The PR owns changes since the common ancestor. Use a single unambiguous base.
            bases = git("merge-base", "--all", previous, head).splitlines()
            if len(bases) != 1 or not SHA.fullmatch(bases[0].decode("ascii")):
                return "android"
            previous = bases[0].decode("ascii")
        else:
            # A first or rewritten dev push has no trusted before/after range for skipping.
            git("merge-base", "--is-ancestor", previous, head)
        return classify_diff(git("diff", "--raw", "--no-renames", "--no-ext-diff", "--no-relative",
                                 "--ignore-submodules=none", "-z", previous, head, "--"))
    except (OSError, UnicodeError, subprocess.CalledProcessError):
        return "android"


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("event", choices=("pull_request", "dev_push"))
    parser.add_argument("previous")
    parser.add_argument("head")
    args = parser.parse_args()
    print(classify_range(args.event, args.previous, args.head))


if __name__ == "__main__":
    main()
