# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import unittest

from issue_response_report import classify, collect, make_report, timestamp


SINCE = timestamp("2026-01-01T00:00:00Z")
AS_OF = timestamp("2026-03-01T00:00:00Z")


def issue(number=1, labels=("type: bug",), **values):
    result = {"number": number, "html_url": "https://github.com/a/b/issues/" + str(number),
              "created_at": "2026-01-01T00:00:00Z", "closed_at": None, "state": "open",
              "user": {"login": "reporter", "type": "User"},
              "labels": [{"name": label} for label in labels], "comments_data": []}
    result.update(values)
    return result


def comment(login="helper", when="2026-01-02T00:00:00Z", kind="User"):
    return {"created_at": when, "html_url": "https://github.com/a/b/issues/1#issuecomment-1",
            "user": {"login": login, "type": kind}}


class ResponseReportTest(unittest.TestCase):
    def report(self, items):
        return make_report(items, SINCE, AS_OF, "a/b")

    def test_bots_and_self_replies_do_not_count(self):
        row = issue(comments_data=[comment("Reporter"), comment("automation", kind="Bot"),
                                   comment("action[bot]"), comment("helper", "2026-01-03T00:00:00Z")])
        result = self.report([row])["issues"][0]
        self.assertEqual(48, result["first_external_human_response_hours"])

    def test_closed_is_not_responded_and_aged_open_denominator_is_explicit(self):
        report = self.report([issue(), issue(2, state="closed", closed_at="2026-02-01T00:00:00Z"),
                              issue(3, comments_data=[comment()])])
        summary = report["summary"]["bug"]
        self.assertEqual(24, summary["median_first_response_hours_responded_only"])
        self.assertEqual(2, summary["unanswered"])
        self.assertEqual(2, summary["open_at_least_30_days"])
        self.assertEqual(1, summary["open_at_least_30_days_unanswered"])

    def test_no_responses_has_null_median_not_zero(self):
        self.assertIsNone(self.report([issue()])["summary"]["bug"]["median_first_response_hours_responded_only"])

    def test_deleted_users_are_unknown_not_unanswered(self):
        response = comment(); response["user"] = None
        report = self.report([issue(comments_data=[response]), issue(2, user=None)])
        self.assertEqual(2, report["summary"]["bug"]["unknown"])
        self.assertEqual(0, report["summary"]["bug"]["unanswered"])

    def test_classification_is_conservative(self):
        self.assertEqual("suspected_bug", classify(issue(labels=("type: bug-suspected",))))
        self.assertEqual("unclassified", classify(issue(labels=(), title="BUG severe crash")))
        self.assertEqual("ambiguous", classify(issue(labels=("type: bug", "type: question"))))
        self.assertEqual("feature", classify(issue(labels=("type: feature", "Feature Request"))))

    def test_exclusions_and_creation_window(self):
        report = self.report([issue(pull_request={}), issue(2, labels=("Security", "type: bug")),
                              issue(3, user={"login": "bot", "type": "Bot"}),
                              issue(4, created_at="2025-12-31T00:00:00Z")])
        self.assertEqual([], report["issues"])
        self.assertEqual({"pull_request": 1, "security_label": 1, "bot_authored": 1}, report["excluded"])

    def test_future_and_precreation_comments_do_not_count(self):
        row = issue(comments_data=[comment(when="2025-12-31T00:00:00Z"),
                                   comment(when="2026-03-02T00:00:00Z")])
        self.assertEqual("unanswered", self.report([row])["issues"][0]["response_observation"])

    def test_missing_comment_data_fails(self):
        row = issue(); del row["comments_data"]
        with self.assertRaises(ValueError): self.report([row])

    def test_paginates_issues_and_comments_and_drops_bodies(self):
        calls = []
        def api(path):
            calls.append(path)
            if path == "repos/a/b": return {"private": False}
            if "/comments?" in path:
                if path.endswith("page=1"): return [comment("reporter") for _ in range(100)]
                return [dict(comment(), body="not retained")]
            if path.endswith("page=1"):
                return [issue(n, pull_request={}) for n in range(1, 100)] + [dict(issue(100), body="not retained", comments=101)]
            return [issue(101, labels=("Security",))]
        snapshot = collect("a/b", SINCE, AS_OF, api)
        self.assertEqual(101, len(snapshot))
        row = next(row for row in snapshot if row["number"] == 100)
        self.assertEqual(101, len(row["comments_data"]))
        self.assertNotIn("body", row)
        self.assertNotIn("body", row["comments_data"][-1])
        self.assertFalse(any("/101/comments" in path for path in calls))
        self.assertTrue(any("issues?" in path and path.endswith("page=2") for path in calls))
        self.assertEqual(1, self.report(snapshot)["summary"]["bug"]["responded"])

    def test_incomplete_collection_and_private_repository_fail(self):
        with self.assertRaises(ValueError):
            collect("a/b", SINCE, AS_OF, lambda _: {"private": True})
        def api(path):
            if path == "repos/a/b": return {"private": False}
            if "/comments?" in path: return []
            return [issue(comments=1)]
        with self.assertRaises(ValueError): collect("a/b", SINCE, AS_OF, api)


if __name__ == "__main__":
    unittest.main()
