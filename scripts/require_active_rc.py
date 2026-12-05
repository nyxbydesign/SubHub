#!/usr/bin/env python3
"""Keep public releases in the active release-candidate family until stable ships."""

from __future__ import annotations

import argparse
from collections.abc import Iterable
from dataclasses import dataclass
import re
import subprocess

if __package__:
    from .dev_release_cycle import SHA, api, git, pages
    from .require_published_rc import (
        github_tag_commit, is_ancestor, local_tag_commit, positive_integer, utc_timestamp, verify_manifest,
    )
    from .release_version import VERSION_FILE, canonical_release_candidate, previous_release_candidate, release_candidate
else:
    from dev_release_cycle import SHA, api, git, pages
    from require_published_rc import (
        github_tag_commit, is_ancestor, local_tag_commit, positive_integer, utc_timestamp, verify_manifest,
    )
    from release_version import VERSION_FILE, canonical_release_candidate, previous_release_candidate, release_candidate


COMPONENT = r"(?:0|[1-9][0-9]*)"
PUBLIC_TAG = re.compile(
    rf"v({COMPONENT})\.({COMPONENT})\.({COMPONENT})(?:(-rc|-dev\.)([1-9][0-9]*))?"
)


@dataclass(frozen=True)
class ReleaseTag:
    name: str
    family: tuple[int, int, int]
    channel: str
    number: int

    @property
    def stable_name(self) -> str:
        major, minor, patch = self.family
        return f"v{major}.{minor}.{patch}"


def parse_tag(tag: str) -> ReleaseTag | None:
    match = PUBLIC_TAG.fullmatch(tag)
    if match is None:
        return None
    major, minor, patch, suffix, number = match.groups()
    channel = {None: "stable", "-rc": "rc", "-dev.": "dev"}[suffix]
    return ReleaseTag(tag, (int(major), int(minor), int(patch)), channel, int(number or "0"))


def select_active(releases: Iterable[object]) -> tuple[tuple[int, int, int] | None, tuple[ReleaseTag, dict] | None]:
    published_stable = []
    candidate_releases = []
    for release in releases:
        if not isinstance(release, dict) or not isinstance(release.get("tag_name"), str):
            raise ValueError("Invalid GitHub release listing")
        tag = parse_tag(release["tag_name"])
        if tag is None or tag.channel == "dev" or release.get("draft") is True:
            continue
        if tag.channel == "rc":
            candidate_releases.append((tag, release))
        elif release.get("prerelease") is not True:
            published_stable.append((tag, release))

    stable_family = max((tag.family for tag, _ in published_stable), default=None)
    open_family = max((tag.family for tag, _ in candidate_releases
                       if stable_family is None or tag.family > stable_family), default=None)
    current_stable = [item for item in published_stable if item[0].family == stable_family]
    open_candidates = [item for item in candidate_releases if item[0].family == open_family]

    # Older release metadata cannot advance or close the currently open family.
    seen_tags = set()
    seen_ids = set()
    for tag, release in current_stable + open_candidates:
        identifier = release.get("id")
        if not positive_integer(identifier) or tag.name in seen_tags or identifier in seen_ids:
            raise ValueError("Ambiguous stable or release candidate publication")
        if (release.get("draft") is not False or release.get("prerelease") is not (tag.channel == "rc")
                or release.get("immutable") is not True):
            raise ValueError(f"{tag.name} must be a correctly classified immutable published release")
        utc_timestamp(release.get("published_at"))
        seen_tags.add(tag.name)
        seen_ids.add(identifier)

    latest = max(open_candidates, key=lambda item: item[0].number, default=None)
    return stable_family, latest


def release_history(repository: str) -> tuple[str, str, tuple[int, int, int] | None, tuple[ReleaseTag, dict] | None]:
    if (not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository)
            or any(part in {".", ".."} for part in repository.split("/"))):
        raise ValueError("Invalid source repository")
    prefix = f"repos/{repository}"
    repo = api(prefix)
    canonical = repo.get("full_name")
    if not isinstance(canonical, str) or canonical.lower() != repository.lower() or not positive_integer(repo.get("id")):
        raise ValueError("GitHub did not identify the exact Release repository")

    stable_family, active = select_active(pages(f"{prefix}/releases"))
    return canonical, prefix, stable_family, active


def require_transition(
    requested: ReleaseTag | None, canonical: str, prefix: str,
    stable_family: tuple[int, int, int] | None, active: tuple[ReleaseTag, dict] | None,
) -> None:
    if active is None:
        if requested is not None and requested.channel == "rc" and (requested.number != 1
                or stable_family is not None and requested.family <= stable_family):
            raise ValueError("A new release candidate family must start at rc1 above the latest published stable version")
        return

    latest, release = active
    next_tag = f"{latest.stable_name}-rc{latest.number + 1}"
    if requested is None or requested.name not in (next_tag, latest.stable_name):
        raise ValueError(f"{latest.name} is active. Publish {next_tag} or the matching stable {latest.stable_name}.")

    source = git("rev-parse", "--verify", "HEAD^{commit}")
    previous_source = github_tag_commit(prefix, latest.name)
    if not SHA.fullmatch(source) or previous_source != local_tag_commit(latest.name):
        raise ValueError("Release candidate checkout does not match the published tag")
    if not is_ancestor(previous_source, source):
        raise ValueError(f"The checked-out source must include the active release candidate {latest.name}")
    verify_manifest(canonical, prefix, release, previous_source)


def resolve(repository: str, tag: str) -> str:
    requested = parse_tag(tag)
    if requested is None:
        raise ValueError("Expected a canonical public stable, dev, or release candidate tag")
    canonical, prefix, stable_family, active = release_history(repository)
    require_transition(requested, canonical, prefix, stable_family, active)
    if active is None:
        return f"No active release candidate family for {tag}."
    return f"Verified active release candidate {active[0].name} for {tag}."


def resolve_dev_candidate(repository: str, previous_revision: str) -> str:
    """Use published history to distinguish a retained marker from an unpublished retry."""
    if previous_revision and not SHA.fullmatch(previous_revision):
        raise ValueError("--previous-revision must be empty or a full Git commit SHA")
    configured = release_candidate(VERSION_FILE.read_text(encoding="utf-8"))
    requested = parse_tag("v" + canonical_release_candidate(configured)) if configured else None
    canonical, prefix, stable_family, active = release_history(repository)
    if (active is None and requested is not None and stable_family is not None
            and requested.family <= stable_family):
        # A marker for a closed family is harmless only if it was retained from the previous source.
        previous = canonical_release_candidate(previous_release_candidate(previous_revision))
        if requested.name == "v" + previous:
            requested = None
    require_transition(requested, canonical, prefix, stable_family, active)
    return configured if requested is not None else ""


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--tag")
    mode.add_argument("--resolve-dev-candidate", action="store_true")
    parser.add_argument("--previous-revision")
    args = parser.parse_args()
    if args.resolve_dev_candidate != (args.previous_revision is not None):
        parser.error("--resolve-dev-candidate requires --previous-revision and --tag forbids it")
    try:
        if args.resolve_dev_candidate:
            message = resolve_dev_candidate(args.repository, args.previous_revision)
        else:
            message = resolve(args.repository, args.tag)
    except (AttributeError, KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Public release refused: {error}\n")
    if message:
        print(message)


if __name__ == "__main__":
    main()
