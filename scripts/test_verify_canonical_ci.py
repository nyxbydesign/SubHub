"""Offline fixtures for public release qualification; no GitHub or Gradle calls."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from scripts import verify_canonical_ci as policy


class CanonicalCiTest(unittest.TestCase):
    def setUp(self):
        self.sha, self.tree = "a" * 40, "b" * 40
        self.workflow = {"id": 17, "path": policy.WORKFLOW, "state": "active"}
        self.run = {"id": 101, "run_number": 12, "run_attempt": 1, "workflow_id": 17,
                    "head_sha": self.sha, "path": policy.WORKFLOW,
                    "repository": {"id": 23}, "head_repository": {"id": 23},
                    "event": "pull_request", "status": "completed", "conclusion": "success"}
        self.receipt = {"schema": 1, "workflowPath": policy.WORKFLOW,
                        "sourceCommit": self.sha, "sourceTree": self.tree,
                        "profile": dict(policy.PROFILE), "runId": 101, "runAttempt": 1}

    def require_run(self, runs):
        return policy.require_run(runs, self.workflow, 23, self.sha)

    def test_exact_source_and_default_profile_qualify(self):
        run = self.require_run([self.run])
        policy.require_receipt(self.receipt, run, self.sha, self.tree)

    def test_recent_workflow_listing_can_recover_an_exact_head_missing_from_search(self):
        path = "repos/example/app/actions/workflows/android-ci.yml/runs"
        other_head = {**self.run, "head_sha": "c" * 40, "run_number": 13}
        with mock.patch.object(policy, "pages", return_value=[]), mock.patch.object(
            policy, "api", return_value={"workflow_runs": [other_head, self.run]}
        ) as api:
            run = self.require_run(policy.workflow_runs(f"{path}?head_sha={self.sha}"))
        api.assert_called_once_with(path + "?per_page=100&page=1")
        policy.require_receipt(self.receipt, run, self.sha, self.tree)

    def test_no_missing_other_head_or_other_workflow_qualification(self):
        for change in ({"head_sha": "c" * 40}, {"workflow_id": 18}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.require_run([{**self.run, **change}])
        with self.assertRaises(ValueError):
            self.require_run([])

    def test_canonical_workflow_must_be_active_at_expected_path(self):
        for change in ({"path": ".github/workflows/other.yml"}, {"state": "disabled_manually"}):
            with self.subTest(change=change), self.assertRaises(ValueError):
                policy.require_run([self.run], {**self.workflow, **change}, 23, self.sha)

    def test_untrusted_run_metadata_is_refused(self):
        for change in ({"path": ".github/workflows/other.yml"},
                       {"repository": {"id": 99}}, {"head_repository": {"id": 99}},
                       {"head_repository": None}, {"event": "push"}):
            run = {**self.run, **change}
            with self.subTest(change=change), self.assertRaises(ValueError):
                self.require_run([run])

    def test_newer_pending_or_failed_run_cannot_fall_back_to_old_green(self):
        outcomes = [("queued", None), ("in_progress", None), ("waiting", None)]
        outcomes += [("completed", value) for value in
                     ("failure", "cancelled", "skipped", "timed_out", "action_required", "stale")]
        for status, conclusion in outcomes:
            newer = {**self.run, "id": 102, "run_number": 13,
                     "status": status, "conclusion": conclusion}
            with self.subTest(status=status, conclusion=conclusion), self.assertRaises(ValueError):
                self.require_run([self.run, newer])

    def test_newer_rerun_attempt_cannot_reuse_first_attempt(self):
        rerun = {**self.run, "run_attempt": 2, "status": "in_progress", "conclusion": None}
        with self.assertRaises(ValueError):
            self.require_run([self.run, rerun])
        rerun.update(status="completed", conclusion="success")
        with self.assertRaises(ValueError):
            policy.require_receipt(self.receipt, self.require_run([self.run, rerun]), self.sha, self.tree)

    def test_wait_reselects_latest_trusted_run_and_never_falls_back(self):
        pending = {**self.run, "id": 102, "run_number": 13,
                   "status": "queued", "conclusion": None}
        newer = {**pending, "id": 103, "run_number": 14, "status": "in_progress"}
        passing = {**newer, "status": "completed", "conclusion": "success"}
        with mock.patch.object(policy, "pages", side_effect=[
                [self.run, pending], [self.run, pending, newer], [self.run, pending, passing],
        ]) as pages, mock.patch.object(policy.time, "sleep") as sleep, mock.patch("builtins.print"):
            selected = policy.wait_for_run("exact-head", self.workflow, 23, self.sha, 60)
            self.assertEqual(passing, selected)
            self.assertEqual([mock.call("exact-head", "workflow_runs")] * 3, pages.call_args_list)
            self.assertEqual([mock.call(policy.POLL_SECONDS)] * 2, sleep.call_args_list)

    def test_wait_refuses_terminal_untrusted_missing_and_api_errors(self):
        pending = {**self.run, "id": 102, "run_number": 13,
                   "status": "in_progress", "conclusion": None}
        cases = (
            ([self.run, {**pending, "status": "completed", "conclusion": "failure"}],
             ValueError, "not a trusted passing"),
            ([self.run, {**pending, "head_repository": {"id": 99}}],
             ValueError, "not a trusted passing"),
            ([], ValueError, "No canonical CI run"),
            ([self.run], ValueError, "lookup regressed"),
            (OSError("API error"), OSError, "API error"),
        )
        for result, error, message in cases:
            with self.subTest(result=result), mock.patch.object(policy, "pages", side_effect=[
                    [self.run, pending], result,
            ]), mock.patch.object(policy.time, "sleep") as sleep, mock.patch("builtins.print"):
                with self.assertRaisesRegex(error, message):
                    policy.wait_for_run("exact-head", self.workflow, 23, self.sha, 60)
                sleep.assert_called_once_with(policy.POLL_SECONDS)

    def test_wait_deadline_bounds_sleep_and_refuses_late_api_success(self):
        pending = {**self.run, "status": "in_progress", "conclusion": None}
        with mock.patch.object(policy, "pages", return_value=[pending]) as pages, \
                mock.patch.object(policy.time, "monotonic", side_effect=[0, 1, 2, 5]), \
                mock.patch.object(policy.time, "sleep") as sleep, mock.patch("builtins.print"):
            with self.assertRaisesRegex(ValueError, "Timed out"):
                policy.wait_for_run("exact-head", self.workflow, 23, self.sha, 5)
            sleep.assert_called_once_with(3)
            pages.assert_called_once()
        with mock.patch.object(policy, "pages", return_value=[self.run]), \
                mock.patch.object(policy.time, "monotonic", side_effect=[0, 6]):
            with self.assertRaisesRegex(ValueError, "Timed out"):
                policy.wait_for_run("exact-head", self.workflow, 23, self.sha, 5)

    def test_only_development_push_can_enable_wait(self):
        for event, ref in (("push", "refs/tags/v1.0.0"), ("workflow_dispatch", "refs/heads/dev")):
            with self.subTest(event=event, ref=ref), mock.patch.dict(
                    os.environ, {"GITHUB_EVENT_NAME": event, "GITHUB_REF": ref}), \
                    mock.patch.object(policy, "api") as api:
                with self.assertRaisesRegex(ValueError, "development branch push"):
                    policy.verify("owner/repo", wait_for_dev_ci=True)
                api.assert_not_called()

    def test_final_lookup_rejects_successful_rerun_after_receipt(self):
        def download(arguments, **_kwargs):
            directory = Path(arguments[arguments.index("--dir") + 1])
            (directory / "qualification.json").write_text(json.dumps(self.receipt), encoding="utf-8")

        for replacement in ({**self.run, "run_attempt": 2},
                            {**self.run, "id": 102, "run_number": 13}):
            with self.subTest(replacement=replacement), \
                    mock.patch.object(policy, "git", side_effect=[self.sha, self.tree]), \
                    mock.patch.object(policy, "api", side_effect=[{"id": 23}, self.workflow, self.run]), \
                    mock.patch.object(policy, "pages", side_effect=[
                        [self.run], [{"name": policy.ARTIFACT, "expired": False}], [self.run, replacement],
                    ]), mock.patch.object(policy.subprocess, "run", side_effect=download):
                with self.assertRaisesRegex(ValueError, "superseded"):
                    policy.verify("owner/repo")

    def test_receipt_binds_head_tree_workflow_attempt_and_configuration(self):
        changes = [{"sourceCommit": "c" * 40}, {"sourceTree": "c" * 40},
                   {"workflowPath": "other.yml"}, {"runId": 100}, {"runAttempt": 2},
                   {"schema": 2}, {"schema": True}, {"extra": True},
                   {"profile": {**policy.PROFILE, "replacementLabCandidate": True}},
                   {"profile": {**policy.PROFILE, "immediateQualityExperiment": True}},
                   {"profile": {**policy.PROFILE, "immediateQualityExperiment": 0}}]
        for change in changes:
            with self.subTest(change=change), self.assertRaises(ValueError):
                policy.require_receipt({**self.receipt, **change}, self.run, self.sha, self.tree)

    def test_record_checks_actual_clean_source_and_generated_flags(self):
        config = "boolean IMMEDIATE_QUALITY_EXPERIMENT = false; boolean REPLACEMENT_LAB_CANDIDATE = false;"
        env = {"QUALIFIED_HEAD": self.sha, "GITHUB_RUN_ID": "101", "GITHUB_RUN_ATTEMPT": "1"}
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory) / "qualification.json"
            with mock.patch.dict(os.environ, env), mock.patch.object(policy, "git", side_effect=[self.sha, "", self.tree]), \
                    mock.patch.object(Path, "read_text", return_value=config):
                policy.record(output)
            self.assertEqual(self.receipt, json.loads(output.read_text(encoding="utf-8")))
            with mock.patch.dict(os.environ, env), mock.patch.object(policy, "git", side_effect=[self.sha, "M app/file"]):
                with self.assertRaises(ValueError):
                    policy.record(output)
            with mock.patch.dict(os.environ, env), mock.patch.object(policy, "git", side_effect=[self.sha, ""]), \
                    mock.patch.object(Path, "read_text", return_value=config.replace("= false", "= true", 1)):
                with self.assertRaises(ValueError):
                    policy.record(output)

    def test_workflow_publication_reuses_canonical_checks_but_keeps_release_variant(self):
        root = Path(__file__).resolve().parent.parent
        ci = (root / policy.WORKFLOW).read_text(encoding="utf-8")
        release = (root / ".github/workflows/release.yml").read_text(encoding="utf-8")
        trigger = ci.split("permissions:", 1)[0]
        self.assertNotIn("push:", trigger)
        self.assertIn("pull_request:", trigger)
        self.assertIn("workflow_dispatch:", trigger)
        self.assertIn("ref: ${{ github.event.pull_request.head.sha || github.sha }}", ci)
        self.assertIn("testDebugUnitTest lintDebug assembleDebug", ci)
        self.assertIn("scripts.test_verify_canonical_ci", ci)
        self.assertIn("scripts.test_analyze_replacement_trace", ci)
        public = release.split("      - name: Build and verify signed release APKs", 1)[1]
        public = public.split('if [[ "$PUBLISH_RELEASE" == "true" ]]; then', 1)[1]
        public = public.split("          else", 1)[0]
        self.assertIn("lintRelease assembleRelease", public)
        self.assertNotIn("testDebugUnitTest", public)
        self.assertNotIn("lintDebug", public)
        self.assertIn("verify_canonical_ci.py verify", release)
        self.assertIn('DEV_BUILD: ${{ github.event_name == \'push\' && github.ref == \'refs/heads/dev\' }}',
                      release)
        self.assertIn('if [[ "$DEV_BUILD" == "true" ]]; then\n'
                      '            wait_args+=(--wait-for-dev-ci --allow-same-tree-pr-ci)', release)
        self.assertIn("pull-requests: read", release)
        self.assertIn("testDebugUnitTest lintDebug lintRelease assembleDebug assembleDebugAndroidTest assembleRelease", release)
        self.assertIn("CI_RUN_NUMBER: ${{ github.run_number }}", release)
        self.assertIn("Verify release signatures", release)

class SameTreeDevMergeTest(unittest.TestCase):
    def setUp(self):
        self.repository = "owner/repo"
        self.prefix = "repos/" + self.repository
        self.workflow_endpoint = self.prefix + "/actions/workflows/android-ci.yml"
        self.endpoint = self.workflow_endpoint + "/runs"
        self.merge, self.before, self.head, self.tree = ("a" * 40, "b" * 40, "c" * 40, "d" * 40)
        self.workflow = {"id": 17, "path": policy.WORKFLOW, "state": "active"}
        self.repository_id = 23
        self.pull = {"id": 9221, "number": 44, "merged": True, "state": "closed",
                     "merged_at": "2026-12-03T17:00:00Z", "merge_commit_sha": self.merge,
                     "base": {"ref": "dev", "repo": {"id": self.repository_id}},
                     "head": {"sha": self.head, "repo": {"id": self.repository_id}}}
        self.run = {"id": 101, "run_number": 12, "run_attempt": 1, "workflow_id": 17,
                    "head_sha": self.head, "path": policy.WORKFLOW,
                    "repository": {"id": self.repository_id}, "head_repository": {"id": self.repository_id},
                    "event": "pull_request", "status": "completed", "conclusion": "success"}
        self.receipt = {"schema": 1, "workflowPath": policy.WORKFLOW,
                        "sourceCommit": self.head, "sourceTree": self.tree, "profile": policy.PROFILE,
                        "runId": self.run["id"], "runAttempt": self.run["run_attempt"]}
        self.event = {"ref": policy.DEV_REF, "before": self.before, "after": self.merge,
                      "repository": {"id": self.repository_id}, "created": False, "deleted": False, "forced": False}
        self.environment = {"GITHUB_ACTIONS": "true", "GITHUB_EVENT_NAME": "push", "GITHUB_REF": policy.DEV_REF,
                            "GITHUB_EVENT_PATH": "trusted-push.json", "GITHUB_REPOSITORY": self.repository,
                            "GITHUB_SHA": self.merge}
        self.merge_parents = f"{self.before} {self.head}"

    def test_only_development_push_can_enable_reuse(self):
        for event, ref in (("push", "refs/tags/v1.0.0"), ("workflow_dispatch", policy.DEV_REF)):
            with self.subTest(event=event, ref=ref), mock.patch.dict(
                    os.environ, {"GITHUB_EVENT_NAME": event, "GITHUB_REF": ref}), \
                    mock.patch.object(policy, "api") as api:
                with self.assertRaisesRegex(ValueError, "development branch push"):
                    policy.verify(self.repository, allow_same_tree_pr_ci=True)
                api.assert_not_called()

    def test_merger_requires_exact_push_parents_and_tree(self):
        cases = [
            ({}, {}, self.merge_parents, self.tree, self.head),
            ({"GITHUB_SHA": self.head}, {}, self.merge_parents, self.tree, None),
            ({"GITHUB_REPOSITORY": "other/repo"}, {}, self.merge_parents, self.tree, None),
            ({}, {"after": self.head}, self.merge_parents, self.tree, None),
            ({}, {"before": self.head}, self.merge_parents, self.tree, None),
            ({}, {"ref": "refs/heads/master"}, self.merge_parents, self.tree, None),
            ({}, {"repository": {"id": 99}}, self.merge_parents, self.tree, None),
            ({}, {"forced": True}, self.merge_parents, self.tree, None),
            ({}, {}, self.before, self.tree, None),
            ({}, {}, self.merge_parents + " " + self.merge, self.tree, None),
            ({}, {}, self.merge_parents, self.merge, None),
        ]
        for env, event, parents, head_tree, expected in cases:
            with self.subTest(env=env, event=event, parents=parents, tree=head_tree), \
                    mock.patch.dict(os.environ, {**self.environment, **env}, clear=True), \
                    mock.patch.object(Path, "read_text", return_value=json.dumps({**self.event, **event})), \
                    mock.patch.object(policy, "git", side_effect=[parents, head_tree]):
                self.assertEqual(expected, policy.same_tree_merge_head(self.prefix, self.repository_id, self.merge, self.tree))
        with mock.patch.dict(os.environ, self.environment, clear=True), \
                mock.patch.object(Path, "read_text", side_effect=FileNotFoundError):
            self.assertIsNone(policy.same_tree_merge_head(self.prefix, self.repository_id, self.merge, self.tree))

    def test_associated_pr_requires_same_repository_base_head_and_actual_merge(self):
        for changed in (
                {"base": {"ref": "master", "repo": {"id": self.repository_id}}},
                {"base": {"ref": "dev", "repo": {"id": 99}}},
                {"head": {"sha": self.head, "repo": {"id": 99}}},
                {"head": {"sha": self.before, "repo": {"id": self.repository_id}}},
                {"merge_commit_sha": self.before}, {"state": "open"},
                {"id": self.pull["id"] + 1}):
            with self.subTest(changed=changed), mock.patch.object(policy, "pages", return_value=[self.pull]), \
                    mock.patch.object(policy, "api", return_value={**self.pull, **changed}):
                with self.assertRaisesRegex(ValueError, "associated PR"):
                    policy.associated_merged_pr(self.prefix, self.repository_id, self.merge, self.head)
        with mock.patch.object(policy, "pages", return_value=[self.pull, {**self.pull, "number": 45}]), \
                mock.patch.object(policy, "api") as api:
            with self.assertRaisesRegex(ValueError, "one trusted"):
                policy.associated_merged_pr(self.prefix, self.repository_id, self.merge, self.head)
            api.assert_not_called()

    def test_dev_push_waits_only_for_plausible_pr_association_and_accepts_new_exact_signal(self):
        exact = {**self.run, "head_sha": self.merge, "id": 102, "run_number": 13}
        for next_runs, pr_response, wanted in (([self.run], [None, 44], ([self.run], self.head, 44)),
                                               ([exact], [None], ([exact], self.merge, None))):
            with self.subTest(next_runs=next_runs), \
                    mock.patch.object(policy, "workflow_runs", side_effect=[[self.run], next_runs]), \
                    mock.patch.object(policy, "same_tree_merge_head", return_value=self.head), \
                    mock.patch.object(policy, "associated_merged_pr", side_effect=pr_response), \
                    mock.patch.object(policy.time, "monotonic", return_value=0), \
                    mock.patch.object(policy.time, "sleep") as sleep, mock.patch("builtins.print"):
                self.assertEqual(wanted, policy.lookup_dev_source(
                    self.endpoint, self.workflow, self.prefix, self.repository_id, self.merge, self.tree, 60))
                sleep.assert_called_once_with(policy.POLL_SECONDS)
        with mock.patch.object(policy, "workflow_runs", return_value=[self.run]), \
                mock.patch.object(policy, "same_tree_merge_head", return_value=None), \
                mock.patch.object(policy, "associated_merged_pr") as association:
            self.assertEqual(([self.run], self.merge, None), policy.lookup_dev_source(
                self.endpoint, self.workflow, self.prefix, self.repository_id, self.merge, self.tree, 60))
            association.assert_not_called()

    def test_status_unmerged_or_missing_association_remains_pending(self):
        unmerged = {**self.pull, "merge_commit_sha": None, "merged": False, "merged_at": None, "state": "open"}
        with mock.patch.object(policy, "pages", return_value=[unmerged]), \
                mock.patch.object(policy, "api", return_value=unmerged):
            self.assertIsNone(policy.associated_merged_pr(self.prefix, self.repository_id, self.merge, self.head))
        with mock.patch.object(policy, "pages", return_value=[]), mock.patch.object(policy, "api") as api:
            self.assertIsNone(policy.associated_merged_pr(self.prefix, self.repository_id, self.merge, self.head))
            api.assert_not_called()

    def test_wait_cannot_lose_newer_ci_signal_or_continue_beyond_deadline(self):
        newer = {**self.run, "id": 102, "run_number": 13, "status": "queued", "conclusion": None}
        with mock.patch.object(policy, "workflow_runs", side_effect=[[self.run, newer], [self.run]]), \
                mock.patch.object(policy, "same_tree_merge_head", return_value=self.head), \
                mock.patch.object(policy, "associated_merged_pr", return_value=None), \
                mock.patch.object(policy.time, "monotonic", return_value=0), \
                mock.patch.object(policy.time, "sleep"), mock.patch("builtins.print"):
            with self.assertRaisesRegex(ValueError, "regressed"):
                policy.lookup_dev_source(self.endpoint, self.workflow, self.prefix, self.repository_id,
                                         self.merge, self.tree, 60)
        with mock.patch.object(policy, "workflow_runs", return_value=[self.run]), \
                mock.patch.object(policy, "same_tree_merge_head", return_value=self.head), \
                mock.patch.object(policy, "associated_merged_pr", return_value=None), \
                mock.patch.object(policy.time, "monotonic", return_value=60), \
                mock.patch.object(policy.time, "sleep") as sleep:
            with self.assertRaisesRegex(ValueError, "Timed out"):
                policy.lookup_dev_source(self.endpoint, self.workflow, self.prefix, self.repository_id,
                                         self.merge, self.tree, 60)
            sleep.assert_not_called()

    def verify_release(self, runs, refreshed, *, receipt=None, latest=None):
        def git(command, *args):
            return {("rev-parse", ("HEAD",)): self.merge,
                    ("rev-parse", ("HEAD^{tree}",)): self.tree,
                    ("show", ("-s", "--format=%P", self.merge)): self.merge_parents,
                    ("rev-parse", (self.head + "^{tree}",)): self.tree}[command, args]

        def api(endpoint):
            return {self.prefix: {"id": self.repository_id}, self.workflow_endpoint: self.workflow,
                    self.prefix + "/pulls/44": self.pull,
                    self.prefix + "/actions/runs/101": latest or self.run}[endpoint]

        def pages(endpoint, key=None):
            if endpoint == self.endpoint:
                return next(history)
            if endpoint == self.prefix + "/commits/" + self.merge + "/pulls":
                return [self.pull]
            if endpoint.endswith("/artifacts?name=" + policy.ARTIFACT) and key == "artifacts":
                return [{"name": policy.ARTIFACT, "expired": False}]
            raise AssertionError(endpoint)

        def download(arguments, **_kwargs):
            directory = Path(arguments[arguments.index("--dir") + 1])
            (directory / "qualification.json").write_text(json.dumps(receipt or self.receipt), encoding="utf-8")

        history = iter([runs, refreshed])
        with mock.patch.dict(os.environ, self.environment, clear=True), \
                mock.patch.object(policy, "git", side_effect=git), \
                mock.patch.object(policy, "api", side_effect=api), \
                mock.patch.object(policy, "pages", side_effect=pages), \
                mock.patch.object(policy.subprocess, "run", side_effect=download) as subprocess_run, \
                mock.patch.object(Path, "read_text", autospec=True, side_effect=lambda path, **kwargs:
                                  json.dumps(self.event) if path.name == "trusted-push.json" else read_text(path, **kwargs)), \
                mock.patch("builtins.print") as output:
            policy.verify(self.repository, wait_for_dev_ci=True, allow_same_tree_pr_ci=True)
            subprocess_run.assert_called_once()
            return output.call_args.args[0]

    def test_exact_merge_and_proven_same_tree_pr_both_qualify(self):
        self.assertIn("via same-tree PR #44 head " + self.head, self.verify_release([self.run], [self.run]))
        exact = {**self.run, "head_sha": self.merge, "event": "workflow_dispatch"}
        exact_receipt = {**self.receipt, "sourceCommit": self.merge}
        self.assertNotIn("via ", self.verify_release([self.run, exact], [self.run, exact],
                                                      receipt=exact_receipt, latest=exact))

    def test_no_stale_pr_reuse_past_newer_pending_failed_or_untrusted_signals(self):
        cases = [
            {"id": 102, "run_number": 13, "status": "queued", "conclusion": None},
            {"id": 102, "run_number": 13, "status": "completed", "conclusion": "failure"},
            {"id": 102, "run_number": 13, "event": "workflow_dispatch"},
            {"run_attempt": 2, "status": "in_progress", "conclusion": None},
        ]
        for changed in cases:
            newer = {**self.run, **changed}
            with self.subTest(changed=changed), self.assertRaisesRegex(ValueError, "not a trusted passing"):
                self.verify_release([self.run], [self.run, newer])
            with self.subTest(initial=changed), self.assertRaisesRegex(ValueError, "not a trusted passing"):
                self.verify_release([self.run, newer], [self.run, newer])
        exact_pending = {**self.run, "head_sha": self.merge, "status": "queued", "conclusion": None}
        with self.assertRaisesRegex(ValueError, "exact merge commit superseded"):
            self.verify_release([self.run], [self.run, exact_pending])
        with self.assertRaisesRegex(ValueError, "receipt does not match"):
            self.verify_release([self.run], [self.run], receipt={**self.receipt, "sourceTree": self.merge})


read_text = Path.read_text


if __name__ == "__main__":
    unittest.main()
