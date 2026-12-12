#!/usr/bin/env python3
"""Require a 48-hour-old release candidate before a public stable release run."""

from __future__ import annotations

import argparse
from datetime import datetime, timedelta
import hashlib
import json
import re
import subprocess

if __package__:
    from .dev_release_cycle import SHA, STABLE_TAG, WORKFLOW, api, git, github, pages, timestamp, trusted_run
    from .release_version import MAX_ANDROID_CODE, parse_version
else:
    from dev_release_cycle import SHA, STABLE_TAG, WORKFLOW, api, git, github, pages, timestamp, trusted_run
    from release_version import MAX_ANDROID_CODE, parse_version


MINIMUM_RC_AGE = timedelta(hours=48)


def positive_integer(value: object) -> bool:
    return type(value) is int and value > 0


def utc_timestamp(value: object) -> datetime:
    if not isinstance(value, str) or not re.fullmatch(
        r"[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\.[0-9]{1,6})?Z", value
    ):
        raise ValueError("Expected a complete GitHub UTC timestamp")
    return timestamp(value)


def local_tag_commit(tag: str) -> str:
    commit = git("rev-parse", "--verify", f"refs/tags/{tag}^{{commit}}")
    if not SHA.fullmatch(commit):
        raise ValueError("Local release tag does not peel to a commit")
    return commit


def is_ancestor(old: str, new: str) -> bool:
    try:
        git("merge-base", "--is-ancestor", old, new)
    except subprocess.CalledProcessError as error:
        if error.returncode == 1:
            return False
        raise
    return True


def stable_run(prefix: str, repository_id: int, run_id: int, tag: str, head: str) -> datetime:
    workflow = api(f"{prefix}/actions/workflows/release.yml")
    if workflow.get("path") != WORKFLOW or not positive_integer(workflow.get("id")):
        raise ValueError("Cannot identify the canonical Release workflow")
    current = api(f"{prefix}/actions/runs/{run_id}")
    if (not trusted_run(current, workflow["id"], repository_id) or current.get("id") != run_id
            or not isinstance(current.get("head_sha"), str) or not SHA.fullmatch(current["head_sha"])):
        raise ValueError("Cannot identify the original stable Release workflow run")
    if current.get("event") == "push":
        if current.get("head_branch") != tag or current["head_sha"] != head:
            raise ValueError("Push run does not identify the checked-out stable tag")
    elif current.get("event") != "workflow_dispatch":
        raise ValueError("Expected a stable tag push or a manual Release workflow run")
    # Dispatch records the ref that selected the workflow. The stable tag independently pins the build source.
    # Creation time does not advance when the same GitHub run is retried.
    return utc_timestamp(current.get("created_at"))


def latest_published_candidate(prefix: str, stable_tag: str) -> tuple[dict, datetime]:
    family = re.compile(rf"{re.escape(stable_tag)}-rc([1-9][0-9]*)")
    matches = []
    seen_tags = set()
    seen_ids = set()
    for release in pages(f"{prefix}/releases"):
        if not isinstance(release, dict) or not isinstance(release.get("tag_name"), str):
            raise ValueError("Invalid GitHub release listing")
        tag = release["tag_name"]
        candidate = family.fullmatch(tag)
        if not candidate:
            continue
        identifier = release.get("id")
        if not positive_integer(identifier) or tag in seen_tags or identifier in seen_ids:
            raise ValueError("Ambiguous release candidate in the GitHub release listing")
        seen_tags.add(tag)
        seen_ids.add(identifier)
        if release.get("draft") is True:
            continue
        if (release.get("draft") is not False or release.get("prerelease") is not True
                or release.get("immutable") is not True):
            raise ValueError(f"{tag} must be a correctly classified immutable published release candidate")
        number = candidate[1]
        matches.append(((len(number), number), release, utc_timestamp(release.get("published_at"))))
    if not matches:
        raise ValueError(f"No matching immutable published RC for {stable_tag}")
    _, release, published_at = max(matches, key=lambda match: match[0])
    return release, published_at


def github_tag_commit(prefix: str, tag: str) -> str:
    ref = api(f"{prefix}/git/ref/tags/{tag}")
    if ref.get("ref") != f"refs/tags/{tag}":
        raise ValueError("GitHub did not return the exact release candidate tag")
    target = ref.get("object")
    seen = set()
    for _ in range(8):
        if not isinstance(target, dict) or not isinstance(target.get("sha"), str) or not SHA.fullmatch(target["sha"]):
            break
        sha = target["sha"]
        if target.get("type") == "commit":
            return sha
        if target.get("type") != "tag" or sha in seen:
            break
        seen.add(sha)
        annotated = api(f"{prefix}/git/tags/{sha}")
        if annotated.get("sha") != sha:
            break
        target = annotated.get("object")
    raise ValueError("GitHub release candidate tag does not peel unambiguously to a commit")


def unique_fields(pairs: list[tuple[str, object]]) -> dict:
    fields = {}
    for key, value in pairs:
        if key in fields:
            raise ValueError("Release candidate manifest contains duplicate JSON fields")
        fields[key] = value
    return fields


def verify_manifest(repository: str, prefix: str, release: dict, commit: str) -> None:
    tag = release["tag_name"]
    name = f"SubHub-{tag[1:]}-update.json"
    assets = [asset for asset in release["assets"] if asset.get("name") == name]
    if len(assets) != 1:
        raise ValueError("Release candidate has no unique canonical updater manifest asset")
    asset = assets[0]
    digest = asset.get("digest")
    if (asset.get("state") != "uploaded" or not positive_integer(asset.get("id"))
            or not positive_integer(asset.get("size")) or asset["size"] > 1024 * 1024
            or not isinstance(digest, str) or not re.fullmatch(r"sha256:[0-9a-f]{64}", digest)
            or asset.get("browser_download_url") != f"https://github.com/{repository}/releases/download/{tag}/{name}"):
        raise ValueError("Release candidate manifest lacks exact published asset metadata")
    raw = github(f"{prefix}/releases/assets/{asset['id']}", "-H", "Accept: application/octet-stream")
    if len(raw) != asset["size"] or "sha256:" + hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError("Release candidate manifest bytes differ from the published digest")
    manifest = json.loads(raw, object_pairs_hook=unique_fields)
    if (not isinstance(manifest, dict) or type(manifest.get("schema")) is not int or manifest["schema"] != 1
            or manifest.get("packageName") != "com.subhub.app" or manifest.get("tag") != tag
            or manifest.get("versionName") != tag[1:] or manifest.get("sourceCommit") != commit
            or manifest.get("prerelease") is not True or not positive_integer(manifest.get("versionCode"))
            or manifest["versionCode"] > MAX_ANDROID_CODE):
        raise ValueError("Release candidate manifest does not identify its tagged prerelease source")


def resolve(repository: str, run_id: int, stable_tag: str) -> tuple[str, str]:
    if (not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository)
            or any(part in {".", ".."} for part in repository.split("/")) or not positive_integer(run_id)):
        raise ValueError("Invalid source repository or Release workflow run ID")
    if not stable_tag.isascii() or not STABLE_TAG.fullmatch(stable_tag):
        raise ValueError("Expected a canonical stable version tag")
    head = git("rev-parse", "--verify", "HEAD^{commit}")
    if head != local_tag_commit(stable_tag) or not is_ancestor(head, "refs/remotes/origin/master"):
        raise ValueError("Stable tag must identify the checked-out source on master")
    try:
        _, stable_name = parse_version(git("show", f"{head}:version.properties"))
    except SystemExit as error:
        raise ValueError("Checked-out stable source has invalid version.properties") from error
    if stable_name != stable_tag[1:]:
        raise ValueError("Stable version.properties does not match the stable tag")

    prefix = f"repos/{repository}"
    repo = api(prefix)
    canonical = repo.get("full_name")
    if not isinstance(canonical, str) or canonical.lower() != repository.lower() or not positive_integer(repo.get("id")):
        raise ValueError("GitHub did not identify the exact Release repository")
    cutoff = stable_run(prefix, repo["id"], run_id, stable_tag, head)
    release, published_at = latest_published_candidate(prefix, stable_tag)
    tag = release["tag_name"]
    if cutoff - published_at < MINIMUM_RC_AGE:
        raise ValueError(
            f"{tag} must be published at least 48 hours before the original stable Release run "
            f"(published {published_at.isoformat()}, run created {cutoff.isoformat()})"
        )
    commit = github_tag_commit(prefix, tag)
    if commit != local_tag_commit(tag):
        raise ValueError("Local release candidate tag does not match GitHub")
    if not is_ancestor(commit, head):
        raise ValueError(f"The stable source must include the latest published release candidate {tag}")
    verify_manifest(canonical, prefix, release, commit)
    return tag, commit


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repository", required=True)
    parser.add_argument("--run-id", required=True, type=int)
    parser.add_argument("--stable-tag", required=True)
    args = parser.parse_args()
    try:
        tag, commit = resolve(args.repository, args.run_id, args.stable_tag)
    except (AttributeError, KeyError, TypeError, ValueError, OSError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Stable release refused: {error}\n")
    print(f"Verified 48-hour-old release candidate {tag} at {commit}.")


if __name__ == "__main__":
    main()
