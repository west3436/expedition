"""Tests nightly_alert.py against a stand-in for GitHub, so nothing is posted.

Usage: python -m unittest discover -s scripts
"""

import re
import unittest
from pathlib import Path

import nightly_alert

WORKFLOWS = Path(__file__).resolve().parent.parent / ".github" / "workflows"
NIGHTLY = ["compat-adapters.yml", "compat-matrix.yml", "full-gametests.yml", "integrity-fuzz.yml"]

# As a job's log has it, with GitHub's timestamps.
LOG = """\
2026-12-28T14:55:39.76Z [14:55:39] [Server thread/INFO] [minecraft/GameTestServer]: 2 required tests failed :(
2026-12-28T14:55:39.76Z [14:55:39] [Server thread/INFO] [minecraft/GameTestServer]:    - the_mover_loses_nothing
2026-12-28T14:55:39.76Z [14:55:39] [Server thread/INFO] [minecraft/GameTestServer]:    - a_second_one
2026-12-28T14:55:39.76Z [14:55:39] [Server thread/INFO] [minecraft/GameTestServer]: =========
2026-12-28T14:55:39.76Z [14:55:39] [Server thread/INFO] [minecraft/GameTestServer]:    - not_in_the_summary
"""


class FakeGitHub:
    def __init__(self):
        self.runs = {}
        self.run_jobs = {}
        self.issues = []
        self.comments = []

    def add_run(self, run_id, name="Integrity fuzz", file="integrity-fuzz.yml", jobs=None, **changes):
        self.runs[run_id] = {
            "name": name,
            "path": f".github/workflows/{file}",
            "event": "schedule",
            "conclusion": "failure",
            "run_attempt": 1,
            "run_number": run_id,
            "html_url": f"https://example.test/runs/{run_id}",
            "head_branch": "main",
            "run_started_at": "2026-12-28T14:51:23Z",
            "head_sha": "e358232",
        } | changes
        self.run_jobs[run_id] = jobs if jobs is not None else [job(1, "part 1"), job(2, "part 2", "success")]

    def run(self, run_id):
        return self.runs[run_id]

    def jobs(self, run_id, attempt):
        return self.run_jobs[run_id]

    def log(self, job_id):
        if job_id == 404:
            raise RuntimeError("HTTP 404")
        return LOG

    def open_issues(self):
        return [i for i in self.issues if i["state"] == "open"]

    def open_issue(self, title, body, labels, login=nightly_alert.BOT):
        number = len(self.issues) + 1
        self.issues.append(
            {"number": number, "title": title, "body": body, "user": {"login": login}, "state": "open"}
        )
        return f"issue {number}"

    def comment(self, number, body):
        self.comments.append((number, body))
        return f"comment on {number}"


def job(job_id, name, conclusion="failure"):
    return {
        "id": job_id,
        "name": name,
        "conclusion": conclusion,
        "html_url": f"https://example.test/jobs/{job_id}",
        "steps": [{"name": "Set up job", "conclusion": "success"}, {"name": "Fuzz", "conclusion": conclusion}],
    }


class NightlyAlertTest(unittest.TestCase):
    def setUp(self):
        self.github = FakeGitHub()

    def test_a_failure_opens_one_issue_and_the_next_night_adds_to_it(self):
        self.github.add_run(10)
        self.github.add_run(11)
        nightly_alert.report(self.github, 10)
        nightly_alert.report(self.github, 11)
        self.assertEqual(len(self.github.issues), 1)
        issue = self.github.issues[0]
        self.assertEqual(issue["title"], "BUILD: the nightly Integrity fuzz fails on main")
        self.assertIn("https://example.test/runs/10", issue["body"])
        self.assertEqual([n for n, _ in self.github.comments], [1])
        self.assertIn("https://example.test/runs/11", self.github.comments[0][1])

    def test_a_matrix_makes_one_report_of_what_failed(self):
        self.github.add_run(10, jobs=[job(3, "part 3"), job(1, "part 1"), job(2, "part 2", "success")])
        nightly_alert.report(self.github, 10)
        self.assertEqual(len(self.github.issues), 1)
        self.assertEqual(self.github.comments, [])
        body = self.github.issues[0]["body"]
        self.assertIn(
            "- [part 1](https://example.test/jobs/1): failure, at `Fuzz`\n"
            "  - GameTest `the_mover_loses_nothing`\n"
            "  - GameTest `a_second_one`\n"
            "- [part 3](https://example.test/jobs/3): failure, at `Fuzz`\n",
            body,
        )
        self.assertNotIn("part 2", body)
        self.assertNotIn("not_in_the_summary", body)

    def test_each_workflow_has_its_own_issue(self):
        self.github.add_run(10)
        self.github.add_run(11, name="Full GameTests", file="full-gametests.yml")
        nightly_alert.report(self.github, 10)
        nightly_alert.report(self.github, 11)
        self.assertEqual(len(self.github.issues), 2)

    def test_a_failure_after_the_issue_is_closed_opens_another(self):
        self.github.add_run(10)
        self.github.add_run(11)
        nightly_alert.report(self.github, 10)
        self.github.issues[0]["state"] = "closed"
        nightly_alert.report(self.github, 11)
        self.assertEqual(len(self.github.issues), 2)
        self.assertEqual(self.github.comments, [])

    def test_a_renamed_issue_is_still_the_workflows_but_someone_elses_is_not(self):
        self.github.add_run(10)
        self.github.add_run(11)
        mark = nightly_alert.marker(self.github.runs[10])
        self.github.open_issue("planted", mark, [], login="someone")
        nightly_alert.report(self.github, 10)
        self.assertEqual(len(self.github.issues), 2)
        self.github.issues[1]["title"] = "renamed"
        nightly_alert.report(self.github, 11)
        self.assertEqual([n for n, _ in self.github.comments], [2])

    def test_a_job_with_no_log_is_still_reported(self):
        self.github.add_run(10, jobs=[job(404, "never started")])
        nightly_alert.report(self.github, 10)
        self.assertIn("never started", self.github.issues[0]["body"])

    def test_only_a_failed_scheduled_run_is_reported(self):
        self.github.add_run(10, event="pull_request")
        self.github.add_run(11, conclusion="success")
        self.github.add_run(12, conclusion=None)
        for run_id in (10, 11, 12):
            self.assertIn("Nothing to report", nightly_alert.report(self.github, run_id))
        self.assertEqual(self.github.issues, [])

    def test_a_dry_run_posts_nothing(self):
        self.github.add_run(10)
        self.assertIn("Would open an issue", nightly_alert.report(self.github, 10, dry_run=True))
        self.assertEqual(self.github.issues, [])
        nightly_alert.report(self.github, 10)
        self.assertIn("Would comment on issue 1", nightly_alert.report(self.github, 10, dry_run=True))
        self.assertEqual(self.github.comments, [])

    def test_the_alert_names_every_nightly_workflow_as_it_names_itself(self):
        """GitHub matches the alert's list by name, and says nothing about a name no workflow has."""
        listed = re.search(
            r"^    workflows:\n((?:      - .*\n)+)", (WORKFLOWS / "nightly-alert.yml").read_text("utf-8"), re.M
        )[1]
        names = [re.search(r"^name: (.*)$", (WORKFLOWS / f).read_text("utf-8"), re.M)[1] for f in NIGHTLY]
        self.assertEqual(sorted(re.findall(r"- (.*)", listed)), sorted(names))


if __name__ == "__main__":
    unittest.main()
