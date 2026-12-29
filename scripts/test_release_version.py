from contextlib import redirect_stderr, redirect_stdout
from io import StringIO
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest

from unittest import mock
from scripts.dev_release_cycle import cycle_history, cycle_sequence, skip_legacy_tags, stable_at, verify_install_order
from scripts import release_version
from scripts.release_version import build_version


class CiReleaseVersionTest(unittest.TestCase):
    def test_local_and_ordinary_private_candidates_keep_source_identity(self):
        self.assertEqual((20, "0.6.4"), build_version(20, "0.6.4"))

    def test_private_replacement_candidate_can_update_installed_dev_in_place(self):
        installed, _ = build_version(21, "0.6.5", 126, True, 1)
        candidate, name = build_version(21, "0.6.5", 128, False)
        self.assertGreater(candidate, installed)
        self.assertEqual((2_100_128, "0.6.5"), (candidate, name))

    def test_development_identity_is_unique_and_in_source_bucket(self):
        self.assertEqual((2_200_260, "0.7.0-dev.1"), build_version(22, "0.7.0", 260, True, 1))
        self.assertEqual((2_200_263, "0.7.0-dev.2"), build_version(22, "0.7.0", 263, True, 2))

    def test_newer_stable_can_replace_dev_without_downgrade(self):
        dev_code, _ = build_version(20, "0.6.4", 123, True, 1)
        stable_code, name = build_version(20, "0.6.4", 124)
        self.assertGreater(stable_code, dev_code)
        self.assertEqual("0.6.4", name)

    def test_old_branch_cannot_replace_next_source_version(self):
        old_code, _ = build_version(20, "0.6.4", 99999, True, 2)
        next_code, _ = build_version(21, "0.6.5", 1, True, 1)
        self.assertGreater(next_code, old_code)

    def test_retries_reuse_identity_without_consuming_a_new_tag(self):
        self.assertEqual(build_version(20, "0.6.4", 123, True, 1),
                         build_version(20, "0.6.4", 123, True, 1))

    def test_invalid_sequences_and_android_overflow_fail_closed(self):
        for run in (0, -1, 100000):
            with self.assertRaises(ValueError):
                build_version(20, "0.6.4", run, True)
        with self.assertRaises(ValueError):
            build_version(21000, "0.6.4", 1, True)
        with self.assertRaises(ValueError):
            build_version(20, "0.6.4", dev=True)
        with self.assertRaises(ValueError):
            build_version(20, "0.6.4-beta.1", 1, True)
        for invalid in (None, 0, 2):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                build_version(20, "0.6.4", 1, True, invalid)
        with self.assertRaises(ValueError):
            build_version(20, "0.6.4", 1, False, 1)


class ReleaseCandidateVersionTest(unittest.TestCase):
    source = "VERSION_CODE=24\nVERSION_NAME=0.8.0\n"
    candidate = source + "RELEASE_CANDIDATE=0.9-rc1\n"
    revision = "a" * 40

    def invoke(self, contents, previous, *args, no_lookup=False):
        with TemporaryDirectory() as temporary:
            version = Path(temporary) / "version.properties"
            version.write_text(contents, encoding="utf-8")
            output = version.with_name("output")
            argv = ["release_version.py", *args, "--github-output", str(output)]
            with mock.patch.object(release_version, "VERSION_FILE", version), mock.patch(
                "sys.argv", argv
            ), mock.patch.object(
                release_version.subprocess, "check_output", side_effect=["commit\n", previous]
            ) as git, redirect_stdout(StringIO()):
                release_version.main()
                if no_lookup:
                    git.assert_not_called()
            return dict(line.split("=", 1) for line in output.read_text(encoding="utf-8").splitlines())

    def development(self, contents, previous, run=102, sequence=62):
        return self.invoke(contents, previous, "--dev-build", "--ci-run-number", str(run),
                           "--dev-sequence", str(sequence), "--previous-revision", self.revision)

    def test_selects_candidate_once_and_retries_reuse_the_same_identity(self):
        expected = {"version_code": "2400102", "version_name": "0.9.0-rc1", "release_tag": "v0.9.0-rc1",
                    "display_version_name": "0.9-rc1", "release_candidate": "0.9-rc1"}
        self.assertEqual(expected, self.development(self.candidate, self.source))
        self.assertEqual(expected, self.development(self.candidate, self.source))

    def test_unchanged_or_cleared_candidate_restores_ordinary_dev_identity(self):
        first = self.development(self.candidate, self.source)
        next_release = self.development(self.candidate, self.candidate, run=103, sequence=63)
        self.assertGreater(int(next_release["version_code"]), int(first["version_code"]))
        self.assertNotEqual(first["release_tag"], next_release["release_tag"])
        self.assertEqual("v0.8.0-dev.63", next_release["release_tag"])
        self.assertEqual("0.8.0-dev.63", next_release["display_version_name"])
        self.assertEqual("", next_release["release_candidate"])
        self.assertEqual(next_release, self.development(self.source, self.candidate, run=103, sequence=63))
        cleared = self.source + "RELEASE_CANDIDATE=\n"
        self.assertEqual(next_release, self.development(cleared, self.candidate, run=103, sequence=63))

    def test_new_candidate_has_a_distinct_canonical_tag_and_code(self):
        selected = self.development(self.candidate.replace("rc1", "rc2"), self.candidate, run=104, sequence=64)
        self.assertEqual("v0.9.0-rc2", selected["release_tag"])
        self.assertEqual("2400104", selected["version_code"])

    def test_resolved_label_controls_public_tag_and_display_name(self):
        build = ("--dev-build", "--ci-run-number", "102", "--dev-sequence", "62")
        selected = self.invoke(self.candidate, self.candidate, *build,
                               "--resolved-release-candidate", "0.9-rc1", no_lookup=True)
        self.assertEqual("v0.9.0-rc1", selected["release_tag"])
        self.assertEqual("0.9-rc1", selected["display_version_name"])
        ordinary = self.invoke(self.candidate, self.candidate, *build,
                               "--resolved-release-candidate", "", no_lookup=True)
        self.assertEqual("v0.8.0-dev.62", ordinary["release_tag"])
        self.assertEqual("", ordinary["release_candidate"])

    def test_resolved_label_rejects_mismatch_and_non_dev_modes(self):
        build = ("--dev-build", "--ci-run-number", "102", "--dev-sequence", "62")
        cases = [(*build, "--resolved-release-candidate", "0.9-rc2"),
                 (*build, "--resolved-release-candidate", "0.9.0-rc1"),
                 (*build, "--resolved-release-candidate", "", "--previous-revision", self.revision),
                 ("--ci-run-number", "102", "--resolved-release-candidate", "0.9-rc1")]
        for args in cases:
            with self.subTest(args=args), self.assertRaises(SystemExit), redirect_stderr(StringIO()):
                self.invoke(self.candidate, self.candidate, *args, no_lookup=True)

    def test_patch_release_candidate_uses_the_same_canonical_and_displayed_version(self):
        configured = self.source + "RELEASE_CANDIDATE=0.9.1-rc1\n"
        selected = self.development(configured, self.candidate, run=104, sequence=64)
        self.assertEqual("v0.9.1-rc1", selected["release_tag"])
        self.assertEqual("0.9.1-rc1", selected["version_name"])
        self.assertEqual(selected["version_name"], selected["display_version_name"])

    def test_zero_patch_alias_cannot_reissue_the_same_immutable_candidate(self):
        explicit = self.source + "RELEASE_CANDIDATE=0.9.0-rc1\n"
        self.assertEqual("v0.9.0-rc1", self.development(explicit, self.source)["release_tag"])
        for current, previous in ((explicit, self.candidate), (self.candidate, explicit)):
            self.assertEqual("v0.8.0-dev.62", self.development(current, previous)["release_tag"])

    def test_ordinary_first_or_rewritten_dev_push_never_reads_previous_revision(self):
        missing = subprocess.CalledProcessError(1, ["git"])
        for contents in (self.source, self.source + "RELEASE_CANDIDATE=\n"):
            for revision in ("0" * 40, self.revision):
                with self.subTest(contents=contents, revision=revision):
                    selected = self.invoke(contents, missing, "--dev-build", "--ci-run-number", "102",
                                           "--dev-sequence", "62", "--previous-revision", revision, no_lookup=True)
                    self.assertEqual("v0.8.0-dev.62", selected["release_tag"])

    def test_configured_candidate_refuses_unproven_predecessor(self):
        missing = subprocess.CalledProcessError(1, ["git"])
        for revision in ("0" * 40, self.revision):
            with self.subTest(revision=revision), self.assertRaises(SystemExit), redirect_stderr(StringIO()):
                self.invoke(self.candidate, missing, "--dev-build", "--ci-run-number", "102",
                            "--dev-sequence", "62", "--previous-revision", revision)

    def test_stable_and_local_builds_ignore_the_configured_candidate(self):
        for args in ([], ["--ci-run-number", "102"], ["--tag", "v0.8.0", "--ci-run-number", "102"]):
            with self.subTest(args=args):
                result = self.invoke(self.candidate, self.source, *args)
                self.assertEqual("v0.8.0", result["release_tag"])
                self.assertEqual("0.8.0", result["display_version_name"])
                self.assertEqual("", result["release_candidate"])
        for args in ([], ["--ci-run-number", "102"], ["--dev-build"],
                     ["--dev-build", "--ci-run-number", "102", "--dev-sequence", "62", "--tag", "v0.8.0"]):
            with self.subTest(args=args), self.assertRaises(SystemExit), redirect_stderr(StringIO()):
                self.invoke(self.candidate, self.source, *args, "--previous-revision", self.revision)
        normal_dev = self.invoke(self.candidate, self.source,
                                 "--dev-build", "--ci-run-number", "102", "--dev-sequence", "62")
        self.assertEqual("v0.8.0-dev.62", normal_dev["release_tag"])

    def test_rejects_malformed_or_duplicate_candidate_properties(self):
        for name in ("v0.9-rc1", "00.9-rc1", "0.9.01-rc1", "0.9-RC1", "0.9-rc0", "0.9-rc01",
                     "0.9-rc.1", "0.9-rc1.2", "0.9-rc1+custom", "0.9-dev.1", "0.９-rc1", "0.9-rc١"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, r"major.minor\[\.patch\]-rcN"):
                release_version.release_candidate(self.source + f"RELEASE_CANDIDATE={name}\n")
        with self.assertRaisesRegex(ValueError, "at most once"):
            release_version.release_candidate(self.candidate + "RELEASE_CANDIDATE=0.9-rc2\n")

    def test_rejects_candidate_components_above_android_parser_signed_64_bit_maximum(self):
        limit = "9223372036854775807"
        over = "9223372036854775808"
        valid = f"{limit}.{limit}.{limit}-rc1"
        self.assertEqual(valid, release_version.canonical_release_candidate(valid))
        for name in (f"{over}.9-rc1", f"0.{over}-rc1", f"0.9.{over}-rc1", "9" * 5000 + ".9-rc1"):
            with self.subTest(length=len(name)), self.assertRaisesRegex(ValueError, "signed 64-bit"):
                release_version.canonical_release_candidate(name)

    def test_rejects_non_commit_or_unreadable_previous_revision(self):
        for revision in ("b5401d09", "0" * 40, "a" * 39 + "/", "HEAD"):
            with self.subTest(revision=revision), self.assertRaisesRegex(ValueError, "full Git commit SHA"):
                release_version.previous_release_candidate(revision)
        with mock.patch.object(release_version.subprocess, "check_output", return_value="tag\n"):
            with self.assertRaisesRegex(ValueError, "must identify a Git commit"):
                release_version.previous_release_candidate(self.revision)
        error = subprocess.CalledProcessError(1, ["git"])
        with mock.patch.object(release_version.subprocess, "check_output", side_effect=["commit\n", error]):
            with self.assertRaisesRegex(ValueError, "Could not read version.properties"):
                release_version.previous_release_candidate(self.revision)
        with mock.patch.object(release_version.subprocess, "check_output", side_effect=["commit\n", ""]):
            with self.assertRaisesRegex(ValueError, "Invalid version.properties at --previous-revision"):
                release_version.previous_release_candidate(self.revision)


class DevelopmentCycleTest(unittest.TestCase):
    @staticmethod
    def workflow_run(number, second, branch="dev", event="push"):
        return {"id": number + 1000, "run_number": number, "event": event,
                "head_branch": branch, "created_at": f"2026-11-12T12:00:{second:02d}Z"}

    def test_cutover_keeps_legacy_slots_and_uses_global_code_for_install(self):
        stable = self.workflow_run(257, 1, "v0.7.0")
        first = self.workflow_run(260, 4)
        self.assertEqual(1, cycle_sequence(first, stable, "2026-11-12T12:00:02Z", [first]))
        self.assertGreater(build_version(22, "0.7.0", 260, True, 1)[0], 2_200_259)

    def test_dev_source_can_target_the_next_version_in_the_current_stable_cycle(self):
        verify_install_order((23, "0.7.1"), 260, 2_200_257)
        verify_install_order((22, "0.7.1"), 260, 2_200_257)
        with self.assertRaisesRegex(ValueError, "Bump dev VERSION_CODE"):
            verify_install_order((21, "0.7.1"), 260, 2_200_257)

    def test_later_stable_resets_display_count_and_excludes_private_and_prepublication_pushes(self):
        stable = self.workflow_run(264, 10, "v0.7.1")
        earlier = self.workflow_run(265, 11)
        private = self.workflow_run(266, 12, event="workflow_dispatch")
        first = self.workflow_run(267, 14)
        second = self.workflow_run(268, 14)
        published = "2026-11-12T12:00:13Z"
        history = [second, first, private, earlier]
        self.assertEqual(1, cycle_sequence(first, stable, published, history))
        self.assertEqual(2, cycle_sequence(second, stable, published, history))
        self.assertEqual(2, cycle_sequence(second, stable, published, history[1:]))
        with self.assertRaisesRegex(ValueError, "Incomplete"):
            cycle_sequence(second, stable, published, [second, first, earlier])
        with self.assertRaisesRegex(ValueError, "does not match"):
            cycle_sequence(second, stable, published, [{**second, "id": 0}, *history[1:]])

    def test_original_run_selects_historical_stable_when_a_retry_runs_later(self):
        earlier = {"id": 7, "tag_name": "v0.7.0", "published_at": "2026-11-12T12:00:10Z",
                   "draft": False, "prerelease": False, "immutable": True}
        newer = {**earlier, "id": 8, "tag_name": "v0.7.1", "published_at": "2026-11-12T12:00:30Z"}
        self.assertEqual(earlier, stable_at([newer, earlier], "2026-11-12T12:00:20Z"))
        self.assertEqual(newer, stable_at([newer, earlier], "2026-11-12T12:00:31Z"))

    def test_listing_keeps_queued_prior_runs_without_reading_before_the_cycle(self):
        repository = {"id": 8}
        trusted = {"workflow_id": 7, "path": ".github/workflows/release.yml",
                   "repository": repository, "head_repository": repository}
        prior = {**self.workflow_run(267, 14), **trusted, "status": "queued"}
        earlier = {**self.workflow_run(266, 12, event="workflow_dispatch"), **trusted}

        def listing():
            yield {**prior, "head_repository": {"id": 9}}
            yield prior
            yield earlier
            self.fail("Cycle lookup read past the final required slot")

        with mock.patch("scripts.dev_release_cycle.pages", return_value=listing()) as pages:
            self.assertEqual([prior, earlier], list(cycle_history("workflow", 7, 8, 266, 268)))
        pages.assert_called_once_with("workflow", key="workflow_runs")

    def test_legacy_immutable_tag_reserves_its_suffix_without_shifting_retries(self):
        anchor = "2026-11-16T12:15:06Z"
        legacy = {"tag_name": "v0.8.0-dev.22", "published_at": "2026-11-16T12:05:28Z",
                  "draft": False, "prerelease": True, "immutable": True}
        other_version = {**legacy, "tag_name": "v0.7.5-dev.21"}
        published_run = {**legacy, "tag_name": "v0.8.0-dev.23", "published_at": "2026-11-30T13:00:00Z"}
        self.assertEqual(21, skip_legacy_tags(21, "0.8.0", anchor, [legacy, other_version]))
        self.assertEqual(23, skip_legacy_tags(22, "0.8.0", anchor, [legacy, other_version]))
        self.assertEqual(23, skip_legacy_tags(22, "0.8.0", anchor, [published_run, legacy, other_version]))
        self.assertEqual(24, skip_legacy_tags(23, "0.8.0", anchor, [published_run, legacy, other_version]))


if __name__ == "__main__":
    unittest.main()
