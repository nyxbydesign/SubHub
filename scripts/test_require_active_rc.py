from contextlib import redirect_stdout
from io import StringIO
import unittest
from unittest.mock import DEFAULT, patch

from scripts import dev_release_cycle, require_active_rc as guard


REPO = "nyxbydesign/SubHub"
PREFIX = "repos/" + REPO
HEAD, PRIOR = "a" * 40, "b" * 40
PREVIOUS = "c" * 40
STABLE = "v0.8.0"
LATEST = "v0.9.0-rc1"
NEXT = "v0.9.0-rc2"


def publication(tag, identifier, **fields):
    return {
        "id": identifier, "tag_name": tag, "draft": False, "prerelease": "-" in tag,
        "immutable": True, "published_at": "2026-12-03T17:45:02Z", **fields,
    }


class ActiveReleaseCandidateTest(unittest.TestCase):
    def setUp(self):
        self.rc = publication(LATEST, 101)
        self.releases = [publication(STABLE, 100), self.rc]
        patched = patch.multiple(
            guard, api=DEFAULT, pages=DEFAULT, git=DEFAULT, github_tag_commit=DEFAULT,
            local_tag_commit=DEFAULT, is_ancestor=DEFAULT, verify_manifest=DEFAULT,
            VERSION_FILE=DEFAULT, previous_release_candidate=DEFAULT,
        )
        self.mocks = patched.start()
        self.addCleanup(patched.stop)
        self.mocks["api"].return_value = {"id": 17, "full_name": REPO}
        self.mocks["pages"].side_effect = lambda _: iter(self.releases)
        self.mocks["git"].return_value = HEAD
        self.mocks["github_tag_commit"].return_value = PRIOR
        self.mocks["local_tag_commit"].return_value = PRIOR
        self.mocks["is_ancestor"].return_value = True

    def configure(self, current, previous):
        self.mocks["VERSION_FILE"].read_text.return_value = f"RELEASE_CANDIDATE={current}\n"
        self.mocks["previous_release_candidate"].return_value = previous

    def test_exact_next_candidate_verifies_the_published_predecessor(self):
        self.assertIn(LATEST, guard.resolve(REPO, NEXT))
        self.mocks["github_tag_commit"].assert_called_once_with(PREFIX, LATEST)
        self.mocks["local_tag_commit"].assert_called_once_with(LATEST)
        self.mocks["is_ancestor"].assert_called_once_with(PRIOR, HEAD)
        self.mocks["verify_manifest"].assert_called_once_with(REPO, PREFIX, self.rc, PRIOR)

    def test_ordinary_prerelease_after_rc_does_not_close_the_active_family(self):
        self.releases.append(publication("v0.8.0-dev.78", 102, published_at="2026-12-04T08:56:21Z"))
        with self.assertRaisesRegex(ValueError, "Publish v0.9.0-rc2 or the matching stable v0.9.0"):
            guard.resolve(REPO, "v0.8.0-dev.79")
        self.mocks["verify_manifest"].assert_not_called()

    def test_matching_stable_allowed_without_superseding_the_existing_stable_gate(self):
        self.assertIn(LATEST, guard.resolve(REPO, "v0.9.0"))
        self.mocks["verify_manifest"].assert_called_once_with(REPO, PREFIX, self.rc, PRIOR)

    def test_skipped_reused_or_different_families_fail_on_an_open_series(self):
        for tag in (LATEST, "v0.9.0-rc3", "v1.0.0-rc1", "v0.9.1", STABLE):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "v0.9.0-rc2"):
                guard.resolve(REPO, tag)

    def test_unpublished_drafts_are_invisible_to_advancement_and_closure(self):
        self.releases.extend((publication(NEXT, 102, draft=True, immutable=False, published_at=None),
                              publication("v0.9.0", 103, draft=True, immutable=False, published_at=None)))
        self.assertIn(LATEST, guard.resolve(REPO, NEXT))
        with self.assertRaisesRegex(ValueError, "v0.9.0-rc2"):
            guard.resolve(REPO, "v0.9.0-rc3")

    def test_older_stable_maintenance_release_does_not_reopen_a_closed_family(self):
        self.releases.extend((publication("v0.9.0", 102),
                              publication("v0.8.1", 103, published_at="2026-12-05T00:00:00Z"),
                              publication("v0.7.0", 104, immutable=False)))
        self.assertIn("No active", guard.resolve(REPO, "v0.9.0-dev.1"))
        self.assertIn("No active", guard.resolve(REPO, "v0.10.0-rc1"))
        self.assertIn("No active", guard.resolve(REPO, "v0.10.0"))
        for tag in (NEXT, "v0.10.0-rc2"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "start at rc1"):
                guard.resolve(REPO, tag)
        self.mocks["verify_manifest"].assert_not_called()

    def test_highest_open_family_and_numeric_candidate_ordinal_lead(self):
        self.releases.extend((publication(NEXT, 102), publication("v0.10.0-rc2", 103),
                              publication("v0.10.0-rc10", 104)))
        self.assertIn("v0.10.0-rc10", guard.resolve(REPO, "v0.10.0-rc11"))
        self.mocks["github_tag_commit"].assert_called_once_with(PREFIX, "v0.10.0-rc10")

    def test_incomplete_or_conflicting_published_metadata_fails_closed(self):
        for issue in ({"immutable": False}, {"prerelease": False}, {"draft": None}, {"published_at": None}):
            with self.subTest(issue=issue), patch.dict(self.rc, issue), self.assertRaises(ValueError):
                guard.resolve(REPO, NEXT)
        self.releases.append(self.rc.copy())
        with self.assertRaisesRegex(ValueError, "Ambiguous"):
            guard.resolve(REPO, NEXT)

    def test_local_unrelated_or_invalid_predecessor_cannot_authorize_release(self):
        with patch.object(guard, "local_tag_commit", return_value=HEAD), self.assertRaisesRegex(ValueError, "checkout"):
            guard.resolve(REPO, NEXT)
        with patch.object(guard, "is_ancestor", return_value=False), self.assertRaisesRegex(ValueError, "include"):
            guard.resolve(REPO, "v0.9.0")
        with patch.object(guard, "verify_manifest", side_effect=ValueError("Manifest digest mismatch")):
            with self.assertRaisesRegex(ValueError, "digest mismatch"):
                guard.resolve(REPO, NEXT)

    def test_reads_beyond_a_full_page_of_ordinary_dev_releases(self):
        first_page = [publication(f"v0.8.0-dev.{number}", number) for number in range(1, 101)]
        with patch.object(guard, "pages", dev_release_cycle.pages):
            with patch.object(dev_release_cycle, "api", side_effect=[first_page, self.releases]) as read_page:
                self.assertIn(LATEST, guard.resolve(REPO, NEXT))
        self.assertEqual(f"{PREFIX}/releases?per_page=100&page=2", read_page.call_args.args[0])

    def test_incorrect_repository_and_noncanonical_public_tag_are_refused(self):
        for tag in ("v0.9-rc2", "v0.9.0-rc02", "v0.9.0-rc٢", "v0.9.0-dev.02"):
            with self.subTest(tag=tag), self.assertRaisesRegex(ValueError, "canonical"):
                guard.resolve(REPO, tag)
        self.mocks["api"].return_value = {"id": 17, "full_name": "other/SubHub"}
        with self.assertRaisesRegex(ValueError, "exact Release repository"):
            guard.resolve(REPO, NEXT)

    def test_unpublished_required_candidate_survives_an_unchanged_source_marker(self):
        self.configure("0.9-rc2", "0.9.0-rc2")
        self.assertEqual("0.9-rc2", guard.resolve_dev_candidate(REPO, PREVIOUS))
        self.mocks["previous_release_candidate"].assert_called_once_with(PREVIOUS)
        self.releases.append(publication(NEXT, 102))
        with self.assertRaisesRegex(ValueError, "v0.9.0-rc3"):
            guard.resolve_dev_candidate(REPO, PREVIOUS)

    def test_removing_retaining_or_skipping_the_active_marker_fails(self):
        for current in ("", "0.9.0-rc1", "0.9-rc3", "0.10-rc1"):
            self.configure(current, "0.9-rc1")
            with self.subTest(current=current), self.assertRaisesRegex(ValueError, "v0.9.0-rc2"):
                guard.resolve_dev_candidate(REPO, PREVIOUS)

    def test_failed_first_rc_can_retry_before_it_is_published(self):
        self.releases.remove(self.rc)
        self.configure("0.9-rc1", "0.9-rc1")
        self.assertEqual("0.9-rc1", guard.resolve_dev_candidate(REPO, PREVIOUS))
        self.mocks["verify_manifest"].assert_not_called()

    def test_closed_family_allows_plain_dev_with_removed_or_unchanged_alias_marker(self):
        self.releases.append(publication("v0.9.0", 102))
        for current in ("", "0.9.0-rc1"):
            self.configure(current, "0.9-rc1")
            self.assertEqual("", guard.resolve_dev_candidate(REPO, PREVIOUS))
        self.configure("0.9.0-rc1", "")
        with self.assertRaisesRegex(ValueError, "above the latest published stable version"):
            guard.resolve_dev_candidate(REPO, PREVIOUS)

    def test_dev_mode_stdout_is_empty_for_ordinary_dev_or_has_only_the_candidate_label(self):
        args = ["require_active_rc.py", "--repository", REPO, "--resolve-dev-candidate", "--previous-revision", PREVIOUS]
        self.configure("0.9-rc2", "0.9-rc1")
        with patch("sys.argv", args), redirect_stdout(StringIO()) as output:
            guard.main()
        self.assertEqual("0.9-rc2\n", output.getvalue())
        self.releases.remove(self.rc)
        self.configure("", "")
        with patch("sys.argv", args), redirect_stdout(StringIO()) as output:
            guard.main()
        self.assertEqual("", output.getvalue())


if __name__ == "__main__":
    unittest.main()
