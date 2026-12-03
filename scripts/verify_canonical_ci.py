"""Require canonical CI for the committed release source before signing and publication."""
import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

WORKFLOW = ".github/workflows/android-ci.yml"
ARTIFACT = "SubHub-canonical-ci"
PROFILE = {"immediateQualityExperiment": False, "replacementLabCandidate": False}
DEV_WAIT_SECONDS = 12 * 60
POLL_SECONDS = 15
PENDING_STATUSES = {"queued", "in_progress", "waiting", "requested", "pending"}
DEV_REF = "refs/heads/dev"
COMMIT = re.compile(r"[0-9a-f]{40}")


class CanonicalRunPending(ValueError):
    """The latest trusted exact-source run has yet to finish."""

    def __init__(self, run):
        super().__init__(f"Canonical CI run {run['id']} attempt {run['run_attempt']} is {run['status']}")
        self.run = run


def run_order(run):
    return run.get("run_number", 0), run.get("run_attempt", 0)


def source_runs(runs, workflow, sha):
    return [run for run in runs if run.get("head_sha") == sha
            and run.get("workflow_id") == workflow.get("id")]


def require_workflow(workflow):
    if (workflow.get("path") != WORKFLOW or workflow.get("state") != "active"
            or type(workflow.get("id")) is not int or workflow["id"] < 1):
        raise ValueError("Canonical CI workflow is unavailable")


def require_run(runs, workflow, repository_id, sha, *, allow_pending=False, pull_request_only=False):
    require_workflow(workflow)
    candidates = source_runs(runs, workflow, sha)
    if not candidates:
        raise ValueError("No canonical CI run exists for the exact release commit")
    run = max(candidates, key=run_order)
    if pull_request_only and (any(type(run.get(field)) is not int or run[field] < 1
                                  for field in ("id", "run_number", "run_attempt"))
                              or any(candidate != run and run_order(candidate) == run_order(run)
                                     for candidate in candidates)):
        raise ValueError("The latest canonical PR CI signal is malformed or ambiguous")
    events = ("pull_request",) if pull_request_only else ("pull_request", "workflow_dispatch")
    if (run.get("path") != WORKFLOW
            or (run.get("repository") or {}).get("id") != repository_id
            or (run.get("head_repository") or {}).get("id") != repository_id
            or run.get("event") not in events):
        raise ValueError("The latest exact-source canonical CI run is not a trusted passing run")
    if (allow_pending and run.get("status") in PENDING_STATUSES
            and run.get("conclusion") is None):
        raise CanonicalRunPending(run)
    if run.get("status") != "completed" or run.get("conclusion") != "success":
        raise ValueError("The latest exact-source canonical CI run is not a trusted passing run")
    return run


def require_receipt(receipt, run, sha, tree):
    if not isinstance(receipt, dict):
        raise ValueError("Canonical CI receipt must be an object")
    expected = {"schema": 1, "workflowPath": WORKFLOW, "sourceCommit": sha,
                "sourceTree": tree, "profile": PROFILE,
                "runId": run["id"], "runAttempt": run["run_attempt"]}
    typed = (type(receipt.get("schema")) is int
             and type(receipt.get("runId")) is int and type(receipt.get("runAttempt")) is int
             and isinstance(receipt.get("profile"), dict)
             and all(type(value) is bool for value in receipt["profile"].values()))
    if not typed or receipt != expected:
        raise ValueError("Canonical CI receipt does not match the source, tree, run attempt and default profile")


def git(*args):
    return subprocess.check_output(["git", *args], text=True).strip()


def record(output):
    source = git("rev-parse", "HEAD")
    if source != os.environ["QUALIFIED_HEAD"] or git("status", "--porcelain"):
        raise ValueError("Canonical CI must test the clean immutable source head")
    config = Path("app/build/generated/source/buildConfig/debug/com/subhub/app/BuildConfig.java").read_text(encoding="utf-8")
    for field in ("IMMEDIATE_QUALITY_EXPERIMENT", "REPLACEMENT_LAB_CANDIDATE"):
        if len(re.findall(r"boolean\s+" + field + r"\s*=\s*false\s*;", config)) != 1:
            raise ValueError("Canonical CI must qualify the default experimental flags")
    receipt = {"schema": 1, "workflowPath": WORKFLOW, "sourceCommit": source,
               "sourceTree": git("rev-parse", "HEAD^{tree}"), "profile": PROFILE,
               "runId": int(os.environ["GITHUB_RUN_ID"]),
               "runAttempt": int(os.environ["GITHUB_RUN_ATTEMPT"])}
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(receipt, indent=2) + "\n", encoding="utf-8")


def api(endpoint):
    return json.loads(subprocess.check_output(["gh", "api", endpoint], text=True))


def pages(endpoint, key=None):
    result = []
    for page in range(1, 101):
        data = api(endpoint + ("&" if "?" in endpoint else "?") + "per_page=100&page=" + str(page))
        rows = data[key] if key is not None else data
        if not isinstance(rows, list) or not all(isinstance(row, dict) for row in rows):
            raise ValueError("Invalid canonical CI lookup response")
        result.extend(rows)
        if len(rows) < 100:
            return result
    raise ValueError("Canonical CI lookup exceeded its pagination bound")


def workflow_runs(endpoint):
    rows = pages(endpoint, "workflow_runs")
    path, _, query = endpoint.partition("?")
    if not rows and query.startswith("head_sha="):
        # A newly completed run can be listed before the SHA search index catches up.
        # require_run still selects the exact trusted head and verifies its receipt.
        return api(path + "?per_page=100&page=1")["workflow_runs"]
    return rows


def wait_for_run(endpoint, workflow, repository_id, sha, wait_seconds, *, initial_runs=None):
    deadline = time.monotonic() + wait_seconds
    latest_order = (0, 0)
    while True:
        runs = initial_runs if initial_runs is not None else workflow_runs(endpoint)
        initial_runs = None
        if time.monotonic() >= deadline:
            raise ValueError("Timed out waiting for exact-source canonical CI")
        try:
            run = require_run(runs, workflow, repository_id, sha, allow_pending=True)
        except CanonicalRunPending as pending:
            if run_order(pending.run) < latest_order:
                raise ValueError("Canonical CI lookup regressed while waiting") from pending
            latest_order = run_order(pending.run)
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise ValueError("Timed out waiting for exact-source canonical CI") from pending
            print(pending, flush=True)
            time.sleep(min(POLL_SECONDS, remaining))
            if time.monotonic() >= deadline:
                raise ValueError("Timed out waiting for exact-source canonical CI") from pending
        else:
            if run_order(run) < latest_order:
                raise ValueError("Canonical CI lookup regressed while waiting")
            return run


def same_repository(value, repository_id):
    return isinstance(value, dict) and type(value.get("id")) is int and value["id"] == repository_id


def same_tree_merge_head(prefix, repository_id, sha, tree):
    if (os.environ.get("GITHUB_ACTIONS") != "true" or os.environ.get("GITHUB_SHA") != sha
            or os.environ.get("GITHUB_REPOSITORY", "").lower() != prefix.removeprefix("repos/").lower()
            or not COMMIT.fullmatch(sha) or not COMMIT.fullmatch(tree)):
        return None
    try:
        event = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))
        parents = git("show", "-s", "--format=%P", sha).split()
    except (KeyError, OSError, ValueError, subprocess.CalledProcessError):
        return None
    if (not isinstance(event, dict) or event.get("ref") != DEV_REF or event.get("after") != sha
            or any(event.get(key) is not False for key in ("created", "deleted", "forced"))
            or not same_repository(event.get("repository"), repository_id)
            or len(parents) != 2 or not all(COMMIT.fullmatch(parent) and parent != "0" * 40 for parent in parents)
            or parents[0] == parents[1] or event.get("before") != parents[0]):
        return None
    head = parents[1]
    try:
        if git("rev-parse", head + "^{tree}") != tree:
            return None
    except subprocess.CalledProcessError:
        return None
    return head


def matches_pr_source(pull, repository_id, head):
    base, source = pull.get("base"), pull.get("head")
    return (isinstance(base, dict) and isinstance(source, dict) and base.get("ref") == "dev"
            and same_repository(base.get("repo"), repository_id)
            and source.get("sha") == head and same_repository(source.get("repo"), repository_id))


def associated_merged_pr(prefix, repository_id, sha, head):
    associated = pages(prefix + "/commits/" + sha + "/pulls")
    if not associated:
        return None
    matching = [pull for pull in associated if pull.get("merge_commit_sha") == sha]
    if not matching:
        # GitHub can associate the right PR before the merged state and resulting SHA become visible.
        matching = [pull for pull in associated if not pull.get("merged_at")
                    and matches_pr_source(pull, repository_id, head)]
    if len(matching) != 1:
        raise ValueError("The exact merge commit does not have one trusted associated PR")
    if not matches_pr_source(matching[0], repository_id, head):
        raise ValueError("The associated PR listing does not match the same-repository dev merge")
    number, pull_id = matching[0].get("number"), matching[0].get("id")
    if type(number) is not int or number < 1 or type(pull_id) is not int or pull_id < 1:
        raise ValueError("The associated PR has invalid identity")
    pull = api(prefix + "/pulls/" + str(number))
    if (not isinstance(pull, dict) or pull.get("number") != number or pull.get("id") != pull_id
            or not matches_pr_source(pull, repository_id, head)):
        raise ValueError("The associated PR does not match the same-repository dev merge")
    if pull.get("merged") is False and not pull.get("merged_at") and pull.get("state") in ("open", "closed"):
        return None
    if (pull.get("merged") is not True or pull.get("state") != "closed" or not pull.get("merged_at")
            or pull.get("merge_commit_sha") != sha):
        raise ValueError("The associated PR does not identify the exact GitHub merge commit")
    return number


def lookup_dev_source(endpoint, workflow, prefix, repository_id, sha, tree, deadline):
    runs = workflow_runs(endpoint)
    if source_runs(runs, workflow, sha):
        return runs, sha, None
    head = same_tree_merge_head(prefix, repository_id, sha, tree)
    if head is None:
        return runs, sha, None
    newest = (0, 0)
    while True:
        if deadline is not None and time.monotonic() >= deadline:
            raise ValueError("Timed out waiting for the GitHub merge association")
        order = max((run_order(run) for run in source_runs(runs, workflow, head)), default=(0, 0))
        if order < newest:
            raise ValueError("Canonical PR CI lookup regressed while waiting for the merge association")
        newest = order
        pr_number = associated_merged_pr(prefix, repository_id, sha, head)
        if deadline is not None and time.monotonic() >= deadline:
            raise ValueError("Timed out waiting for the GitHub merge association")
        if pr_number is not None:
            return runs, head, pr_number
        if deadline is None:
            return runs, sha, None
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ValueError("Timed out waiting for the GitHub merge association")
        print("Waiting for GitHub to associate the dev merge with its PR", flush=True)
        time.sleep(min(POLL_SECONDS, remaining))
        if time.monotonic() >= deadline:
            raise ValueError("Timed out waiting for the GitHub merge association")
        runs = workflow_runs(endpoint)
        if source_runs(runs, workflow, sha):
            return runs, sha, None


def verify(repository, *, wait_for_dev_ci=False, allow_same_tree_pr_ci=False):
    if not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repository):
        raise ValueError("Invalid source repository")
    if (wait_for_dev_ci or allow_same_tree_pr_ci) and (
            os.environ.get("GITHUB_EVENT_NAME"), os.environ.get("GITHUB_REF")) != ("push", DEV_REF):
        raise ValueError("Canonical CI waiting or PR reuse requires a development branch push")
    sha, tree = git("rev-parse", "HEAD"), git("rev-parse", "HEAD^{tree}")
    prefix = "repos/" + repository
    repository_id = api(prefix)["id"]
    workflow_endpoint = prefix + "/actions/workflows/android-ci.yml"
    workflow = api(workflow_endpoint)
    require_workflow(workflow)
    endpoint = workflow_endpoint + "/runs"
    tested_sha = sha
    pr_number = None
    deadline = None
    if allow_same_tree_pr_ci:
        # A SHA-filtered index can omit new work. Reconcile the canonical listing across
        # both heads so an exact merge run always takes precedence over PR reuse.
        deadline = time.monotonic() + DEV_WAIT_SECONDS if wait_for_dev_ci else None
        runs, tested_sha, pr_number = lookup_dev_source(endpoint, workflow, prefix, repository_id, sha, tree, deadline)
    else:
        endpoint += "?head_sha=" + sha
        runs = None
    reused = tested_sha != sha
    if wait_for_dev_ci and not reused:
        remaining = DEV_WAIT_SECONDS if deadline is None else deadline - time.monotonic()
        run = wait_for_run(endpoint, workflow, repository_id, sha, remaining, initial_runs=runs)
    else:
        run = require_run(runs if runs is not None else workflow_runs(endpoint), workflow, repository_id, tested_sha,
                          pull_request_only=reused)
    artifacts = pages(prefix + "/actions/runs/" + str(run["id"]) + "/artifacts?name=" + ARTIFACT, "artifacts")
    artifacts = [item for item in artifacts if item.get("name") == ARTIFACT and item.get("expired") is False]
    if len(artifacts) != 1:
        raise ValueError("The passing canonical CI run has no unique current qualification receipt")
    with tempfile.TemporaryDirectory(prefix="subhub-canonical-ci-") as directory:
        subprocess.run(["gh", "run", "download", str(run["id"]), "--repo", repository,
                        "--name", ARTIFACT, "--dir", directory], check=True)
        files = list(Path(directory).rglob("*"))
        if [path.relative_to(directory).as_posix() for path in files] != ["qualification.json"]:
            raise ValueError("Unexpected canonical CI receipt contents")
        receipt = json.loads((Path(directory) / "qualification.json").read_text(encoding="utf-8"))
    require_receipt(receipt, run, tested_sha, tree)
    # Reconcile the same run after download, including a newly started rerun attempt.
    latest = api(prefix + "/actions/runs/" + str(run["id"]))
    if (latest.get("run_attempt") != run["run_attempt"]
            or latest.get("status") != "completed" or latest.get("conclusion") != "success"):
        raise ValueError("Canonical CI changed while its qualification was being verified")
    if reused:
        direct = require_run([latest], workflow, repository_id, tested_sha, pull_request_only=True)
        if direct["id"] != run["id"] or run_order(direct) != run_order(run):
            raise ValueError("Canonical PR CI run changed while its qualification was being verified")
        current_workflow = api(workflow_endpoint)
        if (any(current_workflow.get(key) != workflow.get(key) for key in ("id", "path", "state"))
                or associated_merged_pr(prefix, repository_id, sha, tested_sha) != pr_number):
            raise ValueError("The merged PR or canonical workflow changed while its qualification was being verified")
    refreshed_runs = workflow_runs(endpoint)
    if reused and source_runs(refreshed_runs, workflow, sha):
        raise ValueError("Canonical CI for the exact merge commit superseded PR qualification")
    refreshed = require_run(refreshed_runs, workflow, repository_id, tested_sha, pull_request_only=reused)
    if (refreshed["id"], refreshed["run_attempt"]) != (run["id"], run["run_attempt"]):
        raise ValueError("A newer canonical CI run superseded the qualification")
    source = f" via same-tree PR #{pr_number} head {tested_sha}" if reused else ""
    print("Canonical CI verified for " + sha + source + " (run " + str(run["id"]) + ")")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="operation", required=True)
    sub.add_parser("record").add_argument("--output", type=Path, required=True)
    verifier = sub.add_parser("verify")
    verifier.add_argument("--repository", required=True)
    verifier.add_argument("--wait-for-dev-ci", action="store_true")
    verifier.add_argument("--allow-same-tree-pr-ci", action="store_true")
    args = parser.parse_args()
    try:
        if args.operation == "record":
            record(args.output)
        else:
            verify(args.repository, wait_for_dev_ci=args.wait_for_dev_ci,
                   allow_same_tree_pr_ci=args.allow_same_tree_pr_ci)
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as error:
        parser.exit(1, "Canonical CI qualification refused: " + str(error) + "\n")


if __name__ == "__main__":
    main()
