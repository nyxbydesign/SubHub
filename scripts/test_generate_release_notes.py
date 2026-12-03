import importlib.util
import sys
import json
import subprocess
import unittest
import tempfile
from pathlib import Path
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("generate_release_notes.py")
SPEC = importlib.util.spec_from_file_location("generate_release_notes", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = MODULE
SPEC.loader.exec_module(MODULE)


class ReleaseNotesTest(unittest.TestCase):
    def test_categorizes_subjects_and_uses_a_concise_body_sentence(self):
        values = MODULE.entries([
            MODULE.Commit("a" * 40, "[feat] Add a velvet dashboard",
                          "Give Home a deliberate hierarchy. Keep the second sentence out."),
            MODULE.Commit("b" * 40, "[fix] Restore update handoff",
                          "Checks: gradle\n\nAndroid now opens the verified installer."),
        ])
        notes = MODULE.changelog_markdown("0.6.0", values)
        self.assertIn("### New", notes)
        self.assertIn("**Add a velvet dashboard** — Give Home a deliberate hierarchy.", notes)
        self.assertIn("### Fixed", notes)
        self.assertIn("Android now opens the verified installer.", notes)
        self.assertNotIn("second sentence", notes)

    def test_repairs_literal_newlines_from_historical_powershell_commits(self):
        values = MODULE.entries([
            MODULE.Commit("c" * 40, "[fix] Respect protection state",
                          "Stop limits when protection stops.\\n\\nChecks: gradle"),
        ])
        self.assertEqual("Stop limits when protection stops.", values[0].detail)
        self.assertEqual(values[0].detail, values[0].detail.rstrip())

    def test_read_commits_preserves_an_empty_final_body(self):
        original = MODULE.run_git
        MODULE.run_git = lambda arguments: "a" * 40 + "\0[fix] Final fix\0\0\0\n"
        try:
            commits = MODULE.read_commits("v0.1.0")
        finally:
            MODULE.run_git = original
        self.assertEqual(1, len(commits))
        self.assertEqual("", commits[0].body)

    def test_real_history_includes_implementation_in_merge_commits(self):
        with tempfile.TemporaryDirectory() as directory:
            def git(*arguments, data=None):
                # Git object headers require literal LF bytes on Windows as well.
                return subprocess.run(["git", *arguments], cwd=directory,
                                      input=None if data is None else data.encode("utf-8"),
                                      stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                      check=True).stdout.decode("utf-8")
            git("init", "--quiet")
            tree = git("mktree", data="").strip()

            def commit(subject, parents=(), commit_tree=tree):
                # Raw synthetic objects keep this history fixture independent of signing configuration.
                raw = "tree " + commit_tree + "\n" + "".join("parent " + parent + "\n" for parent in parents)
                raw += "author Fixture <fixture@example.invalid> 1000000000 +0000\n"
                raw += "committer Fixture <fixture@example.invalid> 1000000000 +0000\n\n"
                raw += subject + "\n\nA change introduced in this commit.\n"
                return git("hash-object", "-w", "-t", "commit", "--stdin", data=raw).strip()

            base = commit("[chore] Baseline")
            left = commit("[fix] Fix a branch detail", (base,))
            right = commit("[docs] Describe the interface", (base,))
            merged = commit("[feat] Add paired device screens", (left, right))
            untyped = commit("Merge implementation", (left, right))
            github_title = "Merge pull request #256 from nyxbydesign/codex/device-access-dashboard"
            clean_github_merge = commit(github_title, (left, right))
            fake_github_merge = commit(github_title, (right,))
            extra_blob = git("hash-object", "-w", "--stdin", data="merge-only edit\n").strip()
            extra_tree = git("mktree", data=f"100644 blob {extra_blob}\textra.txt\n").strip()
            changed_github_merge = commit(github_title, (left, right), extra_tree)
            original = MODULE.run_git
            MODULE.run_git = lambda arguments: git(*arguments)
            try:
                commits = MODULE.read_commits(merged, base)
                self.assertEqual({left, right, merged}, {value.hash for value in commits})
                notes = MODULE.changelog_markdown("0.6.5-dev.1", MODULE.entries(commits))
                self.assertIn("**Add paired device screens**", notes)
                with self.assertRaisesRegex(ValueError, "supported \\[type\\] prefix"):
                    MODULE.entries(MODULE.read_commits(untyped, base))
                clean_notes = MODULE.entries(MODULE.read_commits(clean_github_merge, base))
                self.assertEqual({"Fix a branch detail", "Describe the interface"},
                                 {entry.title for entry in clean_notes})
                for invalid in (fake_github_merge, changed_github_merge):
                    with self.subTest(commit=invalid):
                        with self.assertRaisesRegex(ValueError, "supported \\[type\\] prefix"):
                            MODULE.entries(MODULE.read_commits(invalid, base))

                git("update-ref", "HEAD", left)
                changelog = Path(directory) / "changelog.md"
                release = Path(directory) / "release.md"
                arguments = [str(SCRIPT), "--tag", "HEAD", "--display-tag", "v0.9.0-rc1",
                             "--development-before", base, "--repository", "owner/SubHub",
                             "--changelog-output", str(changelog), "--release-output", str(release)]
                with patch.object(sys, "argv", arguments):
                    self.assertEqual(0, MODULE.main())
                notes = changelog.read_text(encoding="utf-8")
                self.assertIn("Fix a branch detail", notes)
                self.assertNotIn("Baseline", notes)
                self.assertIn(f"compare/{base}...v0.9.0-rc1", release.read_text(encoding="utf-8"))

                second_candidate = commit("[fix] Fix the preview", (left,))
                stable = commit("[feat] Add the final change", (second_candidate,))
                git("tag", "v0.8.0", base)
                git("tag", "v0.8.0-dev.1", left)
                git("tag", "v0.9.0-rc1", left)
                git("tag", "v0.9.0-rc2", second_candidate)
                git("tag", "v0.9.0", stable)
                self.assertEqual("v0.8.0", MODULE.previous_tag("v0.9.0"))
                history = MODULE.release_history("v0.9.0")
                self.assertEqual(["v0.9.0", "v0.8.0"], [record.tag for record in history])
                self.assertIn("Fix a branch detail", history[0].notes)
                self.assertIn("Fix the preview", history[0].notes)
            finally:
                MODULE.run_git = original

    def test_push_display_tag_requires_a_canonical_preview_identity(self):
        before = "a" * 40
        for tag in ("v0.9.0", "v0.9.0-beta.1", "v0.9-rc1", "v0.9.0-rc01", "v0.9.0-rc1-extra",
                    "v0.9.0-dev.0", "v0.9.0-dev.1-extra"):
            with self.subTest(tag=tag), patch.object(sys, "argv", [
                str(SCRIPT), "--tag", "HEAD", "--display-tag", tag, "--development-before", before,
            ]):
                with self.assertRaisesRegex(SystemExit, "Display tags require HEAD"):
                    MODULE.main()
        for source, push in (("HEAD", []), ("v0.9.0", ["--development-before", before])):
            with self.subTest(source=source), patch.object(sys, "argv", [
                str(SCRIPT), "--tag", source, "--display-tag", "v0.9.0-rc1", *push,
            ]):
                with self.assertRaisesRegex(SystemExit, "Display tags require HEAD"):
                    MODULE.main()

    def test_omits_release_bump_noise_but_keeps_other_maintenance(self):
        values = MODULE.entries([
            MODULE.Commit("d" * 40, "[chore] Bump SubHub to 0.6.0", ""),
            MODULE.Commit("f" * 40, "[build] Release SubHub 0.6.0", ""),
            MODULE.Commit("e" * 40, "[chore] Refresh bundled model metadata", ""),
        ])
        self.assertEqual(["Refresh bundled model metadata"], [value.title for value in values])

    def test_rejects_untyped_release_commits(self):
        with self.assertRaisesRegex(ValueError, "supported \\[type\\] prefix"):
            MODULE.entries([MODULE.Commit("f" * 40, "misc update", "")])

    def test_release_keeps_download_guidance_separate_from_changelog(self):
        changelog = MODULE.changelog_markdown(
            "0.6.0", [MODULE.Entry("feat", "Add release notes", "")]
        )
        release = MODULE.release_markdown(
            "0.6.0", changelog, "bozo-industries/SubHub", "v0.5.2", "v0.6.0"
        )
        self.assertLess(release.index("## What’s new"), release.index("## Choose your APK"))
        self.assertIn("compare/v0.5.2...v0.6.0", release)

    def test_legacy_history_keeps_useful_untyped_commits(self):
        values = MODULE.entries([
            MODULE.Commit("a" * 40, "feat: add Dom and Sub modes", "Two clear views."),
            MODULE.Commit("b" * 40, "Polish an early control", "Keep the layout coherent."),
        ], strict=False)
        self.assertEqual(["feat", "refactor"], [value.kind for value in values])
        self.assertEqual("add Dom and Sub modes", values[0].title)

    def test_previous_release_base_excludes_automatic_dev_tags(self):
        original = MODULE.run_git
        calls = []
        def run(arguments):
            calls.append(arguments)
            return "v0.6.4\n"
        MODULE.run_git = run
        try:
            self.assertEqual("v0.6.4", MODULE.previous_tag("HEAD"))
        finally:
            MODULE.run_git = original
        self.assertIn("--exclude", calls[0])
        self.assertIn("v*-dev.*", calls[0])

    def test_development_notes_use_the_actual_push_range(self):
        original = MODULE.run_git
        before = "a" * 40
        calls = []
        def run(arguments):
            calls.append(arguments)
            return ""
        MODULE.run_git = run
        try:
            self.assertEqual(before, MODULE.development_base(before))
        finally:
            MODULE.run_git = original
        self.assertEqual([["merge-base", "--is-ancestor", before, "HEAD"]], calls)

    def test_imported_history_base_requires_exact_published_tree_identity(self):
        original = MODULE.run_git
        def run(arguments):
            if arguments[0] == "describe":
                raise subprocess.CalledProcessError(128, arguments)
            if arguments[0] == "merge-base":
                return ""
            self.assertEqual("rev-parse", arguments[0])
            return "tree-identity\ntree-identity\n"
        MODULE.run_git = run
        try:
            self.assertEqual(MODULE.SOURCE_HISTORY_EQUIVALENTS["v0.6.3"], MODULE.previous_tag("HEAD"))
        finally:
            MODULE.run_git = original

    def test_imported_history_base_rejects_a_different_tree(self):
        original = MODULE.run_git
        MODULE.run_git = lambda arguments: "old-tree\nchanged-tree\n" if arguments[0] == "rev-parse" else ""
        try:
            with self.assertRaisesRegex(ValueError, "published tree"):
                MODULE.equivalent_source_base("HEAD")
        finally:
            MODULE.run_git = original

    def test_new_and_rewritten_branches_do_not_replay_unrelated_legacy_history(self):
        original = MODULE.run_git
        def run(arguments):
            if arguments[0] == "merge-base":
                raise subprocess.CalledProcessError(1, arguments)
            self.assertEqual(["rev-parse", "HEAD^"], arguments)
            return "b" * 40 + "\n"
        MODULE.run_git = run
        try:
            for before in ("", "0" * 40, "a" * 40):
                self.assertEqual("b" * 40, MODULE.development_base(before))
        finally:
            MODULE.run_git = original

    def test_history_outputs_collapsible_markdown_and_app_json(self):
        records = [MODULE.ReleaseRecord(
            "0.5.3", "v0.5.3", "## What’s new\n\n- Better Home\n",
            "2026-08-26T12:00:00+00:00",
        )]
        markdown = MODULE.history_markdown(records)
        self.assertIn("<details open>", markdown)
        self.assertIn("SubHub 0.5.3", markdown)
        payload = json.loads(MODULE.history_json(records, "bozo-industries/SubHub"))
        self.assertEqual("v0.5.3", payload[0]["tag"])
        self.assertIn("Better Home", payload[0]["notes"])


if __name__ == "__main__":
    unittest.main()
