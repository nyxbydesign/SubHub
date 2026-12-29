import hashlib
import json
import subprocess
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlsplit

from scripts import dev_release_cycle, require_published_rc as guard


REPO = "bozo-industries/SubHub"
PREFIX = "repos/" + REPO
HEAD, RC, ANNOTATED, OTHER = (character * 40 for character in "abcd")
STABLE = "v0.9.0"
TAG = f"{STABLE}-rc1"
RUN_ID = 101
CUTOFF = "2026-12-03T12:00:00Z"
OLDEST_REQUIRED_PUBLICATION = "2026-12-01T12:00:00Z"


class PublishedReleaseCandidateTest(unittest.TestCase):
    def setUp(self):
        self.repo = {"id": 17, "full_name": REPO}
        self.workflow = {"id": 29, "path": dev_release_cycle.WORKFLOW}
        self.run = {
            "id": RUN_ID, "workflow_id": 29, "path": dev_release_cycle.WORKFLOW,
            "repository": {"id": 17}, "head_repository": {"id": 17},
            "event": "push", "head_branch": STABLE, "head_sha": HEAD,
            "created_at": CUTOFF, "run_started_at": "2026-12-03T12:30:00Z",
        }
        self.tags = {STABLE: HEAD}
        self.refs = {}
        self.annotated = {}
        self.assets = {}
        self.releases = []
        self.requests = []
        self.source = "VERSION_CODE=25\nVERSION_NAME=0.9.0\n"
        self.ancestors = {(HEAD, "refs/remotes/origin/master"), (RC, HEAD)}
        self.release = self.add_release(TAG, RC, 73)
        self.refs[TAG]["object"] = {"type": "tag", "sha": ANNOTATED}
        self.annotated[ANNOTATED] = {"sha": ANNOTATED, "object": {"type": "commit", "sha": RC}}
        for module, name, implementation in (
            (dev_release_cycle, "github", self.github), (guard, "github", self.github), (guard, "git", self.git),
        ):
            mock = patch.object(module, name, implementation)
            mock.start()
            self.addCleanup(mock.stop)

    def add_release(self, tag, commit, identifier):
        name = f"SubHub-{tag[1:]}-update.json"
        release = {
            "id": identifier, "tag_name": tag, "draft": False, "prerelease": True, "immutable": True,
            "published_at": OLDEST_REQUIRED_PUBLICATION,
            "assets": [{"id": 1000 + identifier, "state": "uploaded", "name": name,
                        "browser_download_url": f"https://github.com/{REPO}/releases/download/{tag}/{name}"}],
        }
        self.replace_manifest(release, json.dumps({
            "schema": 1, "packageName": "com.subhub.app", "tag": tag, "versionName": tag[1:],
            "versionCode": 2_400_299, "sourceCommit": commit, "prerelease": True,
        }).encode())
        self.releases.append(release)
        self.tags[tag] = commit
        self.refs[tag] = {"ref": f"refs/tags/{tag}", "object": {"type": "commit", "sha": commit}}
        return release

    def replace_manifest(self, release, raw):
        asset = release["assets"][0]
        self.assets[asset["id"]] = raw
        asset["size"] = len(raw)
        asset["digest"] = "sha256:" + hashlib.sha256(raw).hexdigest()

    def github(self, endpoint, *options):
        self.requests.append(endpoint)
        if endpoint == PREFIX:
            response = self.repo
        elif endpoint == f"{PREFIX}/actions/workflows/release.yml":
            response = self.workflow
        elif endpoint == f"{PREFIX}/actions/runs/{RUN_ID}":
            response = self.run
        elif endpoint.startswith(f"{PREFIX}/releases?"):
            query = parse_qs(urlsplit(endpoint).query)
            self.assertEqual(["100"], query["per_page"])
            start = (int(query["page"][0]) - 1) * 100
            response = self.releases[start:start + 100]
        elif endpoint.startswith(f"{PREFIX}/git/ref/tags/"):
            response = self.refs[endpoint.rsplit("/", 1)[1]]
        elif endpoint.startswith(f"{PREFIX}/git/tags/"):
            response = self.annotated[endpoint.rsplit("/", 1)[1]]
        elif endpoint.startswith(f"{PREFIX}/releases/assets/"):
            self.assertEqual(("-H", "Accept: application/octet-stream"), options)
            return self.assets[int(endpoint.rsplit("/", 1)[1])]
        else:
            self.fail(f"Unexpected GitHub request {endpoint}")
        self.assertEqual((), options)
        return json.dumps(response).encode()

    def git(self, *args):
        if args == ("rev-parse", "--verify", "HEAD^{commit}"):
            return HEAD
        if args[:2] == ("rev-parse", "--verify"):
            return self.tags[args[2].removeprefix("refs/tags/").removesuffix("^{commit}")]
        if args == ("show", f"{HEAD}:version.properties"):
            return self.source
        if args[:2] == ("merge-base", "--is-ancestor"):
            if args[2:] in self.ancestors:
                return ""
            raise subprocess.CalledProcessError(1, args)
        self.fail(f"Unexpected Git command {args}")

    def resolve(self):
        return guard.resolve(REPO, RUN_ID, STABLE)

    def test_published_annotated_rc_on_earlier_source_qualifies_stable(self):
        self.assertEqual((TAG, RC), self.resolve())
        self.assertIn(f"{PREFIX}/git/tags/{ANNOTATED}", self.requests)

    def test_manual_dispatch_is_bound_to_its_run_and_the_separate_stable_checkout(self):
        self.run.update(event="workflow_dispatch", head_branch="master", head_sha=OTHER)
        self.assertEqual((TAG, RC), self.resolve())

    def test_rc_history_is_paginated_and_ordered_numerically_within_the_family(self):
        self.releases[:0] = [{"tag_name": f"v0.8.0-dev.{number}"} for number in range(1, 101)]
        self.add_release(f"{STABLE}-rc2", RC, 74)
        self.add_release(f"{STABLE}-rc10", RC, 75)
        self.assertEqual((f"{STABLE}-rc10", RC), self.resolve())
        self.assertIn(f"{PREFIX}/releases?per_page=100&page=2", self.requests)

    def test_latest_rc_must_be_an_ancestor_even_when_an_older_rc_is_one(self):
        next_tag = f"{STABLE}-rc2"
        self.add_release(next_tag, OTHER, 74)
        with self.assertRaisesRegex(ValueError, f"stable source must include.*{next_tag}"):
            self.resolve()

    def test_draft_does_not_restart_the_wait(self):
        draft = self.add_release(f"{STABLE}-rc2", OTHER, 74)
        draft.update(draft=True, immutable=False, published_at=None)
        self.assertEqual((TAG, RC), self.resolve())

    def test_exact_48_hour_boundary(self):
        cases = (
            ("2026-12-01T12:00:01Z", False),
            ("2026-12-01T12:00:00.000001Z", False),
            (OLDEST_REQUIRED_PUBLICATION, True),
            ("2026-12-01T11:59:59Z", True),
        )
        for published_at, eligible in cases:
            with self.subTest(published_at=published_at), patch.dict(self.release, published_at=published_at):
                if eligible:
                    self.assertEqual((TAG, RC), self.resolve())
                else:
                    with self.assertRaisesRegex(ValueError, f"{TAG} must be published at least 48 hours"):
                        self.resolve()

    def test_newer_publication_blocks_an_older_rc_even_after_the_run_starts(self):
        next_tag = f"{STABLE}-rc2"
        newer = self.add_release(next_tag, RC, 74)
        for published_at in ("2026-12-03T11:00:00Z", "2026-12-03T12:01:00Z"):
            with self.subTest(published_at=published_at), patch.dict(newer, published_at=published_at):
                with self.assertRaisesRegex(ValueError, f"{next_tag} must be published at least 48 hours"):
                    self.resolve()

    def test_retry_does_not_change_the_original_cutoff(self):
        self.release["published_at"] = "2026-12-01T12:00:01Z"
        self.run.update(run_attempt=2, run_started_at="2026-12-04T12:00:00Z")
        with self.assertRaisesRegex(ValueError, "at least 48 hours before the original stable Release run"):
            self.resolve()

    def test_refuses_missing_or_noncanonical_release_family(self):
        self.releases.clear()
        for tag in ("v0.9-rc1", f"{STABLE}-rc0", f"{STABLE}-rc01", f"{STABLE}-rc1٢",
                    f"{STABLE}-dev.1", "v0.8.0-rc1"):
            self.add_release(tag, RC, 73)
        with self.assertRaisesRegex(ValueError, "No matching"):
            self.resolve()

    def test_refuses_nonstable_output_tag(self):
        for tag in (TAG, "v0.09.0", "v0.9", "v0.9.١٠"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "canonical stable"):
                guard.resolve(REPO, RUN_ID, tag)

    def test_refuses_missing_or_invalid_latest_published_rc(self):
        with patch.dict(self.release, draft=True), self.assertRaisesRegex(ValueError, "No matching"):
            self.resolve()
        newer = self.add_release(f"{STABLE}-rc2", RC, 74)
        for field, rejected in (("draft", None), ("immutable", False), ("prerelease", False)):
            with self.subTest(field=field, rejected=rejected), patch.dict(newer, {field: rejected}):
                with self.assertRaisesRegex(ValueError, "immutable published release candidate"):
                    self.resolve()

    def test_refuses_incomplete_provider_timestamps(self):
        for record, field in ((self.run, "created_at"), (self.release, "published_at")):
            for value in ("2026-12-03Z", "2026-12-03 11:59:59Z", "2026-12-03T11:59:59+00:00"):
                with self.subTest(field=field, value=value), patch.dict(record, {field: value}):
                    with self.assertRaisesRegex(ValueError, "complete GitHub UTC timestamp"):
                        self.resolve()

    def test_refuses_ambiguous_release_tags_and_ids(self):
        self.releases.append(dict(self.release))
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            self.resolve()
        self.releases.pop()
        self.add_release(f"{STABLE}-rc2", RC, self.release["id"])
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            self.resolve()

    def test_refuses_untrusted_repo_workflow_and_run(self):
        for record, field, rejected in (
            (self.repo, "full_name", "other/SubHub"), (self.workflow, "path", ".github/workflows/other.yml"),
            (self.run, "id", 999), (self.run, "workflow_id", 999), (self.run, "head_repository", {"id": 1}),
            (self.run, "repository", {"id": 1}), (self.run, "event", "pull_request"),
            (self.run, "head_sha", RC), (self.run, "head_branch", "dev"), (self.run, "created_at", None),
        ):
            with self.subTest(field=field, rejected=rejected), patch.dict(record, {field: rejected}):
                with self.assertRaises(ValueError):
                    self.resolve()

    def test_refuses_wrong_checked_out_stable_tag_version_or_branch(self):
        with patch.dict(self.tags, {STABLE: OTHER}), self.assertRaisesRegex(ValueError, "master"):
            self.resolve()
        with patch.object(self, "source", "VERSION_CODE=24\nVERSION_NAME=0.8.0\n"):
            with self.assertRaisesRegex(ValueError, "version.properties"):
                self.resolve()
        self.ancestors.remove((HEAD, "refs/remotes/origin/master"))
        with self.assertRaisesRegex(ValueError, "master"):
            self.resolve()

    def test_refuses_moved_nonancestor_and_unpeelable_rc(self):
        with patch.dict(self.tags, {TAG: OTHER}), self.assertRaisesRegex(ValueError, "does not match GitHub"):
            self.resolve()
        self.ancestors.remove((RC, HEAD))
        with self.assertRaisesRegex(ValueError, "must include the latest published release candidate"):
            self.resolve()
        self.annotated[ANNOTATED]["object"] = {"type": "tag", "sha": ANNOTATED}
        with self.assertRaisesRegex(ValueError, "peel unambiguously"):
            self.resolve()

    def test_refuses_missing_duplicate_or_misaddressed_manifest_asset(self):
        original = self.release["assets"][0]
        for assets in ([], [original, original], [dict(original, name="SubHub-0.9-rc1-update.json")],
                       [dict(original, browser_download_url="https://example.invalid/manifest")],
                       [dict(original, state="new")], [dict(original, digest="sha256:wrong")]):
            with self.subTest(assets=assets), patch.dict(self.release, {"assets": assets}):
                with self.assertRaisesRegex(ValueError, "manifest"):
                    self.resolve()

    def test_refuses_invalid_manifest_identity_and_bytes(self):
        asset = self.release["assets"][0]
        original = self.assets[asset["id"]]
        with patch.dict(self.assets, {asset["id"]: original + b" "}):
            with self.assertRaisesRegex(ValueError, "digest"):
                self.resolve()
        manifest = json.loads(original)
        for field, rejected in (("schema", True), ("packageName", "foreign.app"), ("tag", STABLE),
                                ("versionName", "0.9-rc1"), ("sourceCommit", HEAD),
                                ("prerelease", 1), ("versionCode", 0), ("versionCode", 2_100_000_001)):
            with self.subTest(field=field, rejected=rejected):
                self.replace_manifest(self.release, json.dumps(dict(manifest, **{field: rejected})).encode())
                with self.assertRaisesRegex(ValueError, "tagged prerelease source"):
                    self.resolve()
        self.replace_manifest(self.release, original[:-1] + b', "schema": 1}')
        with self.assertRaisesRegex(ValueError, "duplicate JSON fields"):
            self.resolve()

    def test_api_unavailability_never_allows_publication(self):
        with patch.object(guard, "github", side_effect=ValueError("GitHub could not read the asset")):
            with self.assertRaisesRegex(ValueError, "could not read"):
                self.resolve()
        def unavailable_listing(endpoint, *options):
            if endpoint.startswith(f"{PREFIX}/releases?"):
                raise ValueError("GitHub could not read the release listing")
            return self.github(endpoint, *options)
        with patch.object(dev_release_cycle, "github", unavailable_listing):
            with self.assertRaisesRegex(ValueError, "could not read"):
                self.resolve()


if __name__ == "__main__":
    unittest.main()
