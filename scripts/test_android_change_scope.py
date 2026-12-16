import subprocess
import unittest
from unittest.mock import patch

from scripts import android_change_scope as policy


BEFORE = "a" * 40
HEAD = "b" * 40
MERGE_BASE = "c" * 40


def diff_entry(path, old=b"100644", new=b"100644", status=b"M"):
    return b":" + b" ".join((old, new, b"0000000", b"0000000", status)) + b"\0" + path + b"\0"


class AndroidChangeScopeTest(unittest.TestCase):
    def test_docs_only_commit(self):
        diff = b"".join(diff_entry(path) for path in (
            b"README.md", b"AGENTS.md", b"docs/embedded\nnewline\tname.md",
            b"docs/SubHub-\xff.png"))
        self.assertEqual("docs", policy.classify_diff(diff))

    def test_pipeline_and_lab_changes_do_not_require_android(self):
        for path in (b".github/workflows/release.yml", b".github/dependabot.yml",
                     b"scripts/verify_canonical_ci.py", b"tools/report.py",
                     b"training/example/train.py", b".gitignore"):
            with self.subTest(path=path):
                self.assertEqual("tooling", policy.classify_diff(
                    diff_entry(b"docs/readme.md") + diff_entry(path)))

    def test_mixed_and_unknown_changes_require_android(self):
        for path in (b"app/src/main/AndroidManifest.xml", b"gradle/wrapper/gradle-wrapper.properties",
                     b"build.gradle", b"settings.gradle", b"gradlew", b"gradlew.bat",
                     b"gradle.properties", b"version.properties", b"other/module.gradle",
                     b"docs2/readme.md", b"scripts"):
            with self.subTest(path=path):
                self.assertEqual("android", policy.classify_diff(
                    diff_entry(b".github/workflows/release.yml") + diff_entry(path)))

    def test_copy_or_rename_cannot_hide_a_changed_app_path(self):
        removed = diff_entry(b"app/src/main/java/Test.java", new=b"000000", status=b"D")
        added = diff_entry(b"docs/Test.java", old=b"000000", status=b"A")
        self.assertEqual("android", policy.classify_diff(added + removed))
        self.assertEqual("docs", policy.classify_diff(
            added + diff_entry(b"docs/old.md", new=b"000000", status=b"D")))

    def test_mode_changes_and_malformed_records(self):
        self.assertEqual("docs", policy.classify_diff(diff_entry(b"docs/run.sh", new=b"100755")))
        for raw in (diff_entry(b"gradlew", new=b"100755"),
                    diff_entry(b"docs/link", new=b"120000", status=b"T"),
                    diff_entry(b"docs/vendor", new=b"160000", status=b"T"),
                    diff_entry(b"docs/a.md")[:-1],
                    b":100644 100644 001 002 R100\0docs/old.md\0app/file\0"):
            with self.subTest(raw=raw):
                self.assertEqual("android", policy.classify_diff(raw))

    def test_pr_classifies_its_merge_base_to_exact_checked_out_head(self):
        with patch.object(policy, "git", side_effect=[
                HEAD.encode(), MERGE_BASE.encode(), diff_entry(b"docs/guide.md")]) as git:
            self.assertEqual("docs", policy.classify_range("pull_request", BEFORE, HEAD))
        self.assertEqual(("merge-base", "--all", BEFORE, HEAD), git.call_args_list[1].args)
        self.assertEqual(("diff", "--raw", "--no-renames", "--no-ext-diff", "--no-relative",
                          "--ignore-submodules=none", "-z", MERGE_BASE, HEAD, "--"),
                         git.call_args_list[2].args)

    def test_dev_push_uses_its_complete_before_to_head_tree_delta(self):
        with patch.object(policy, "git", side_effect=[
                HEAD.encode(), b"", diff_entry(b".github/workflows/android-ci.yml")]) as git:
            self.assertEqual("tooling", policy.classify_range("dev_push", BEFORE, HEAD))
        self.assertEqual(("merge-base", "--is-ancestor", BEFORE, HEAD), git.call_args_list[1].args)
        self.assertEqual((BEFORE, HEAD, "--"), git.call_args_list[2].args[-3:])

    def test_missing_invalid_or_rewritten_range_requires_android(self):
        for event, previous, head in (
                ("dev_push", "0" * 40, HEAD), ("dev_push", "missing", HEAD),
                ("pull_request", BEFORE, "HEAD"), ("manual", BEFORE, HEAD)):
            with self.subTest(event=event, previous=previous, head=head), patch.object(policy, "git") as git:
                self.assertEqual("android", policy.classify_range(event, previous, head))
                git.assert_not_called()
        for event, output in (
                ("dev_push", subprocess.CalledProcessError(1, ["git"])),
                ("dev_push", subprocess.CalledProcessError(128, ["git"])),
                ("pull_request", b""),
                ("pull_request", f"{BEFORE}\n{MERGE_BASE}\n".encode())):
            with self.subTest(event=event, output=output), patch.object(policy, "git", side_effect=[
                    HEAD.encode(), output]) as git:
                self.assertEqual("android", policy.classify_range(event, BEFORE, HEAD))
                self.assertEqual(2, git.call_count)
        with patch.object(policy, "git", return_value=BEFORE.encode()) as git:
            self.assertEqual("android", policy.classify_range("pull_request", BEFORE, HEAD))
            git.assert_called_once()


if __name__ == "__main__":
    unittest.main()
