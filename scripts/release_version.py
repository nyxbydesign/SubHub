#!/usr/bin/env python3
"""Read, validate, or update SubHub's single release-version source."""

from __future__ import annotations

import argparse
import re
import subprocess
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
VERSION_FILE = ROOT / "version.properties"
SEMVER = re.compile(r"^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-[0-9A-Za-z.-]+)?$")
RC_NAME = re.compile(r"(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)(?:\.(0|[1-9][0-9]*))?-(rc[1-9][0-9]*)")
MAX_VERSION_COMPONENT = "9223372036854775807"
CI_CODE_STRIDE = 100_000
MAX_ANDROID_CODE = 2_100_000_000


def read_version() -> tuple[int, str]:
    return parse_version(VERSION_FILE.read_text(encoding="utf-8"))


def version_values(contents: str) -> dict[str, str]:
    values: dict[str, str] = {}
    for line in contents.splitlines():
        if line and not line.lstrip().startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            key = key.strip()
            if key == "RELEASE_CANDIDATE" and key in values:
                raise ValueError("RELEASE_CANDIDATE must be specified at most once")
            values[key] = value.strip()
    return values


def parse_version(contents: str) -> tuple[int, str]:
    values = version_values(contents)
    try:
        code = int(values["VERSION_CODE"])
        name = values["VERSION_NAME"]
    except (KeyError, ValueError) as exc:
        raise SystemExit(f"Invalid {VERSION_FILE.name}: {exc}") from exc
    if not 1 <= code <= MAX_ANDROID_CODE:
        raise SystemExit("VERSION_CODE must be a valid positive Android integer")
    if not SEMVER.fullmatch(name):
        raise SystemExit("VERSION_NAME must be semantic versioning, for example 0.2.0")
    return code, name


def release_candidate(contents: str) -> str:
    candidate = version_values(contents).get("RELEASE_CANDIDATE", "")
    canonical_release_candidate(candidate)
    return candidate


def canonical_release_candidate(candidate: str) -> str:
    if not candidate:
        return ""
    match = RC_NAME.fullmatch(candidate)
    if match is None:
        raise ValueError("RELEASE_CANDIDATE must use major.minor[.patch]-rcN, for example 0.9-rc1")
    major, minor, patch, label = match.groups()
    patch = patch or "0"
    if any((len(value), value) > (len(MAX_VERSION_COMPONENT), MAX_VERSION_COMPONENT)
           for value in (major, minor, patch)):
        raise ValueError("RELEASE_CANDIDATE numeric version components must fit a signed 64-bit integer")
    return f"{major}.{minor}.{patch}-{label}"


def previous_release_candidate(revision: str) -> str:
    if not re.fullmatch(r"[0-9a-f]{40}", revision) or revision == "0" * 40:
        raise ValueError("--previous-revision must identify a full Git commit SHA")
    try:
        object_type = subprocess.check_output(
            ["git", "cat-file", "-t", revision], cwd=ROOT, text=True, stderr=subprocess.PIPE
        ).strip()
        if object_type != "commit":
            raise ValueError("--previous-revision must identify a Git commit")
        contents = subprocess.check_output(
            ["git", "show", f"{revision}:version.properties"], cwd=ROOT,
            encoding="utf-8", stderr=subprocess.PIPE,
        )
    except subprocess.CalledProcessError as exc:
        raise ValueError("Could not read version.properties from --previous-revision") from exc
    try:
        parse_version(contents)
    except (SystemExit, ValueError) as exc:
        raise ValueError("Invalid version.properties at --previous-revision") from exc
    return release_candidate(contents)


def write_version(code: int, name: str, candidate: str = "") -> None:
    contents = f"VERSION_CODE={code}\nVERSION_NAME={name}\n"
    if candidate:
        contents += f"RELEASE_CANDIDATE={candidate}\n"
    VERSION_FILE.write_text(
        contents,
        encoding="utf-8",
        newline="\n",
    )


def build_version(code: int, name: str, run_number: int | None = None,
                  dev: bool = False, dev_sequence: int | None = None) -> tuple[int, str]:
    """Reserve a source-version bucket, then order all CI channels within it."""
    if not dev and dev_sequence is not None:
        raise ValueError("Only development builds can have a dev cycle sequence")
    if run_number is None:
        if dev:
            raise ValueError("Development builds require a CI run number")
        return code, name
    if not 1 <= run_number < CI_CODE_STRIDE:
        raise ValueError("CI run number exhausted its version bucket; migrate the code scheme")
    effective = code * CI_CODE_STRIDE + run_number
    if effective > MAX_ANDROID_CODE:
        raise ValueError("CI version code exceeds Android's supported limit")
    if not SEMVER.fullmatch(name) or "-" in name:
        raise ValueError("CI builds require a stable semantic base version")
    if dev and (dev_sequence is None or not 1 <= dev_sequence <= run_number):
        raise ValueError("Development builds require a valid dev cycle sequence")
    return effective, f"{name}-dev.{dev_sequence}" if dev else name


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--tag", help="Require an exact v<versionName> release tag")
    parser.add_argument("--set-version", help="Write a new semantic VERSION_NAME")
    parser.add_argument("--version-code", type=int, help="VERSION_CODE used with --set-version")
    parser.add_argument("--github-output", type=Path, help="Append name/code values for Actions")
    parser.add_argument("--ci-run-number", type=int, help="Release workflow sequence shared by both channels")
    parser.add_argument("--dev-build", action="store_true", help="Append the unique development suffix")
    parser.add_argument("--dev-sequence", type=int, help="Display number within the published stable cycle")
    parser.add_argument("--previous-revision", help="Previous revision of a trusted development push")
    parser.add_argument("--resolved-release-candidate", help="RC label selected by the public release gate, or empty for a dev tag")
    args = parser.parse_args()

    try:
        if (args.previous_revision is not None or args.resolved_release_candidate is not None) and (
            not args.dev_build or args.ci_run_number is None or args.tag or args.set_version
        ):
            raise ValueError("Release candidate selection requires a development CI build")
        if args.previous_revision is not None and args.resolved_release_candidate is not None:
            raise ValueError("Use either the previous-revision preview or the resolved RC label")

        contents = VERSION_FILE.read_text(encoding="utf-8")
        code, name = parse_version(contents)
        candidate = release_candidate(contents)
        if args.set_version:
            if not SEMVER.fullmatch(args.set_version):
                parser.error("--set-version must be semantic versioning")
            next_code = args.version_code if args.version_code is not None else code + 1
            if next_code <= code:
                parser.error("the new VERSION_CODE must be greater than the current code")
            code, name = next_code, args.set_version
            write_version(code, name, candidate)

        if args.tag and args.tag != f"v{name}":
            raise ValueError(f"Tag {args.tag!r} does not match VERSION_NAME {name!r}; expected v{name}")
        code, name = build_version(code, name, args.ci_run_number, args.dev_build, args.dev_sequence)
        display_name = name
        selected_candidate = args.resolved_release_candidate or ""
        if selected_candidate and selected_candidate != candidate:
            raise ValueError("The resolved RC label does not match version.properties")
        if candidate and args.previous_revision is not None:
            previous = previous_release_candidate(args.previous_revision)
            canonical_candidate = canonical_release_candidate(candidate)
            if canonical_candidate != canonical_release_candidate(previous):
                selected_candidate = candidate
        if selected_candidate:
            display_name = selected_candidate
            name = canonical_release_candidate(selected_candidate)
    except ValueError as exception:
        parser.error(str(exception))

    if args.github_output:
        with args.github_output.open("a", encoding="utf-8", newline="\n") as output:
            output.write(f"version_code={code}\nversion_name={name}\nrelease_tag=v{name}\n"
                         f"display_version_name={display_name}\nrelease_candidate={selected_candidate}\n")
    print(f"SubHub {display_name} (versionCode {code})")


if __name__ == "__main__":
    main()
