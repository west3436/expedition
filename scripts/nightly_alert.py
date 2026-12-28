#!/usr/bin/env python3
"""Raise an issue for a nightly run that failed on main (#134).

Reads a failed workflow run from GitHub's API: its jobs, the steps that failed in each, and the
GameTests its logs say failed. Opens an issue for the workflow, or comments on the one already open,
so a failure that lasts has one issue with a comment a night. The issue is known by a marker in its
body and by who opened it, so it can be renamed and relabelled, and nobody else can plant one.

Usage: python scripts/nightly_alert.py [--dry-run] <run id>
The repository is $GITHUB_REPOSITORY. --dry-run reads everything, and prints what it would post.
Needs Python 3 and its standard library, and the gh command, signed in or with $GH_TOKEN.
The Nightly alert workflow (.github/workflows/nightly-alert.yml) runs it.
"""

import argparse
import json
import os
import re
import subprocess
import sys

# Who opens the issues: the workflow's own token.
BOT = "github-actions[bot]"
LABELS = ["type: bug", "area: build"]
PASSED = {"success", "skipped", "neutral"}
# How many failed GameTests of one job a report names.
MOST_TESTS = 20

# The GameTest server's summary: "3 required tests failed :(", then a line for each.
SUMMARY = re.compile(r"\[minecraft/GameTestServer\]: \d+ required tests failed")
FAILED_TEST = re.compile(r"\[minecraft/GameTestServer\]:\s+- ([\w.:/-]+)\s*$")


class GitHub:
    """The few calls the alert makes, through gh."""

    def __init__(self, repository):
        self.root = f"repos/{repository}"

    def run(self, run_id):
        return json.loads(self._gh(f"{self.root}/actions/runs/{run_id}"))

    def jobs(self, run_id, attempt):
        pages = self._pages(f"{self.root}/actions/runs/{run_id}/attempts/{attempt}/jobs?per_page=100")
        return [job for page in pages for job in page["jobs"]]

    def log(self, job_id):
        return self._gh(f"{self.root}/actions/jobs/{job_id}/logs")

    def open_issues(self):
        pages = self._pages(f"{self.root}/issues?state=open&per_page=100")
        return [issue for page in pages for issue in page if "pull_request" not in issue]

    def open_issue(self, title, body, labels):
        return self._post(f"{self.root}/issues", {"title": title, "body": body, "labels": labels})["html_url"]

    def comment(self, number, body):
        return self._post(f"{self.root}/issues/{number}/comments", {"body": body})["html_url"]

    def _pages(self, path):
        return json.loads(self._gh("--paginate", "--slurp", path))

    def _post(self, path, fields):
        return json.loads(self._gh("--method", "POST", "--input", "-", path, body=json.dumps(fields)))

    @staticmethod
    def _gh(*args, body=None):
        done = subprocess.run(
            ["gh", "api", *args], input=body, capture_output=True, encoding="utf-8", errors="replace", check=False
        )
        if done.returncode != 0:
            raise RuntimeError(f"gh api {' '.join(args)}: {done.stderr.strip()}")
        return done.stdout


def failed_tests(log):
    """The GameTests a job's log lists as failed, each once, in order."""
    tests = []
    listing = False
    for line in log.splitlines():
        if SUMMARY.search(line):
            listing = True
        elif listing:
            test = FAILED_TEST.search(line)
            if test is None:
                listing = False
            elif test[1] not in tests:
                tests.append(test[1])
    return tests


def what_failed(github, jobs):
    """A Markdown list of the jobs that failed, with the steps and the GameTests that did."""
    lines = []
    for job in sorted(jobs, key=lambda j: j["name"]):
        if (job["conclusion"] or "success") in PASSED:
            continue
        steps = [f"`{s['name']}`" for s in job.get("steps") or [] if (s["conclusion"] or "success") not in PASSED]
        at = f", at {', '.join(steps)}" if steps else ""
        lines.append(f"- [{job['name']}]({job['html_url']}): {job['conclusion'].replace('_', ' ')}{at}")
        try:
            tests = failed_tests(github.log(job["id"]))
        except RuntimeError as e:
            # A job that never started has no log. The report is worth more than the names.
            print(f"No log for {job['name']}: {e}", file=sys.stderr)
            continue
        lines += [f"  - GameTest `{t}`" for t in tests[:MOST_TESTS]]
        if len(tests) > MOST_TESTS:
            lines.append(f"  - and {len(tests) - MOST_TESTS} more GameTests")
    return "\n".join(lines) or "- No job failed by itself: see the run's page."


def marker(run):
    """Names the workflow by its file, which outlives a change of its name. Hidden in the issue's body."""
    return f"<!-- nightly-alert: {run['path'].split('@')[0]} -->"


def report(github, run_id, dry_run=False):
    """Opens the workflow's issue, or adds to the one that is open. Returns what it did."""
    run = github.run(run_id)
    if run["event"] != "schedule" or run["conclusion"] in PASSED | {None}:
        return f"Nothing to report: run {run_id} is a {run['event']} run, and its conclusion is {run['conclusion']}."
    attempt = run["run_attempt"]
    again = f" (attempt {attempt})" if attempt > 1 else ""
    failure = (
        f"The nightly [{run['name']} run {run['run_number']}]({run['html_url']}){again} failed"
        f" on {run['head_branch']} on {run['run_started_at'][:10]}, at {run['head_sha']}.\n\n"
        f"{what_failed(github, github.jobs(run_id, attempt))}\n"
    )

    mark = marker(run)
    mine = [i for i in github.open_issues() if i["user"]["login"] == BOT and mark in (i["body"] or "")]
    if mine:
        # The oldest, if someone has reopened one beside another.
        number = min(i["number"] for i in mine)
        if dry_run:
            return f"Would comment on issue {number}:\n\n{failure}"
        return f"Commented: {github.comment(number, failure)}"

    title = f"BUILD: the nightly {run['name']} fails on {run['head_branch']}"
    body = (
        f"{failure}\n"
        "Each later night that fails adds a comment here. Close this once it's fixed: a failure after that"
        f" opens a new issue.\n\n{mark}\n"
    )
    if dry_run:
        return f"Would open an issue, labelled {', '.join(LABELS)}:\n\n{title}\n\n{body}"
    return f"Opened: {github.open_issue(title, body, LABELS)}"


def main():
    parser = argparse.ArgumentParser(description="Raise an issue for a nightly run that failed.")
    parser.add_argument("run_id", type=int)
    parser.add_argument("--dry-run", action="store_true", help="print what it would post, and post nothing")
    args = parser.parse_args()
    print(report(GitHub(os.environ["GITHUB_REPOSITORY"]), args.run_id, args.dry_run))


if __name__ == "__main__":
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    main()
