#!/usr/bin/env python3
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

"""Produce classified public-issue response evidence using read-only GitHub APIs."""

import argparse
from collections import Counter
from datetime import datetime, timezone
import json
from pathlib import Path
import re
from statistics import median
import subprocess


TYPE_LABELS = {
    "type: bug": "bug", "type: bug-suspected": "suspected_bug",
    "type: feature": "feature", "feature request": "feature",
    "type: question": "question", "type: docs": "documentation",
    "type: discussion": "discussion", "type: enhancement": "enhancement",
}


def timestamp(value):
    result = datetime.fromisoformat(value.replace("Z", "+00:00"))
    if result.tzinfo is None:
        raise ValueError("Timestamps must include a timezone")
    return result


def labels_of(issue):
    return {label["name"].lower() for label in issue.get("labels", [])}


def is_bot(user):
    return bool(user and (user.get("type") == "Bot" or
                         user.get("login", "").lower().endswith("[bot]")))


def classify(issue):
    labels = labels_of(issue)
    kinds = {TYPE_LABELS[label] for label in labels if label in TYPE_LABELS}
    if len(kinds) > 1:
        return "ambiguous"
    if kinds:
        return next(iter(kinds))
    return "other" if any(label.startswith("type:") for label in labels) else "unclassified"


def exclusion(issue):
    if "pull_request" in issue:
        return "pull_request"
    if "security" in labels_of(issue):
        return "security_label"
    if is_bot(issue.get("user")):
        return "bot_authored"
    return None


def gh_api(endpoint):
    result = subprocess.run(
        ["gh", "api", "--method", "GET", endpoint],
        check=True, capture_output=True, text=True,
    )
    return json.loads(result.stdout)


def collect(repo, since, as_of, api=gh_api):
    """Paginate by creation time, not REST's updated-since filter or Search's result cap."""
    if api("repos/" + repo)["private"]:
        raise ValueError("Only public repositories are supported")
    issues, seen = [], set()
    page = 1
    while True:
        batch = api("repos/{}/issues?state=all&sort=created&direction=desc&per_page=100&page={}".format(repo, page))
        if not isinstance(batch, list):
            raise ValueError("Expected an issues page")
        for issue in batch:
            created = timestamp(issue["created_at"])
            if since <= created <= as_of and issue["number"] not in seen:
                seen.add(issue["number"])
                # Never retain issue/comment bodies or titles in the snapshot or report.
                item = {key: issue.get(key) for key in
                        ("number", "html_url", "created_at", "closed_at", "state", "user", "labels")}
                if "pull_request" in issue:
                    item["pull_request"] = True
                item["comments_data"] = []
                if not exclusion(item):
                    comment_page = 1
                    while True:
                        comments = api("repos/{}/issues/{}/comments?per_page=100&page={}".format(
                            repo, issue["number"], comment_page))
                        if not isinstance(comments, list):
                            raise ValueError("Expected a comments page")
                        item["comments_data"].extend(
                            {key: comment.get(key) for key in ("html_url", "created_at", "user")}
                            for comment in comments
                        )
                        if len(comments) < 100:
                            break
                        comment_page += 1
                    if len(item["comments_data"]) < issue.get("comments", 0):
                        raise ValueError("Comment count changed or data is incomplete; rerun the collection")
                issues.append(item)
        if len(batch) < 100 or (batch and timestamp(batch[-1]["created_at"]) < since):
            break
        page += 1
    return issues


def make_report(issues, since, as_of, repo):
    rows, excluded = [], Counter()
    for issue in issues:
        created = timestamp(issue["created_at"])
        if not since <= created <= as_of:
            continue
        reason = exclusion(issue)
        if reason:
            excluded[reason] += 1
            continue
        if "comments_data" not in issue:
            raise ValueError("Comment data is required, even when empty")
        author = (issue.get("user") or {}).get("login")
        replies, uncertain = [], not bool(author)
        for comment in issue["comments_data"]:
            when = timestamp(comment["created_at"])
            if not created <= when <= as_of:
                continue
            user = comment.get("user")
            if is_bot(user):
                continue
            login = (user or {}).get("login")
            if not login:
                uncertain = True
            elif author and login.lower() != author.lower():
                replies.append(comment)
        replies.sort(key=lambda comment: timestamp(comment["created_at"]))
        first = replies[0] if replies else None
        hours = (timestamp(first["created_at"]) - created).total_seconds() / 3600 if first else None
        # Unknown authors can hide an earlier reply: do not call the known reply the first.
        observation = "unknown" if uncertain else ("responded" if first else "unanswered")
        rows.append({
            "number": issue["number"], "url": issue["html_url"],
            "category": classify(issue), "labels": sorted(labels_of(issue)),
            "state_at_collection": issue["state"], "created_at": issue["created_at"],
            "closed_at": issue.get("closed_at"),
            "age_days": (as_of - created).total_seconds() / 86400,
            "response_observation": observation,
            "first_external_human_response_hours": hours if observation == "responded" else None,
            "response_url": first["html_url"] if observation == "responded" else None,
        })
    summary = {}
    for category in sorted({row["category"] for row in rows}):
        group = [row for row in rows if row["category"] == category]
        observed = [row["first_external_human_response_hours"] for row in group
                    if row["response_observation"] == "responded"]
        aged_open = [row for row in group if row["state_at_collection"] == "open" and row["age_days"] >= 30]
        summary[category] = {
            "total": len(group), "responded": len(observed),
            "unanswered": sum(row["response_observation"] == "unanswered" for row in group),
            "unknown": sum(row["response_observation"] == "unknown" for row in group),
            "median_first_response_hours_responded_only": median(observed) if observed else None,
            "open_at_least_30_days": len(aged_open),
            "open_at_least_30_days_unanswered": sum(row["response_observation"] == "unanswered" for row in aged_open),
            "open_at_least_30_days_unknown": sum(row["response_observation"] == "unknown" for row in aged_open),
        }
    return {
        "repository": repo, "created_since_inclusive": since.isoformat(),
        "as_of": as_of.isoformat(), "excluded": dict(sorted(excluded.items())),
        "summary": summary, "issues": sorted(rows, key=lambda row: row["number"]),
        "limitations": [
            "Labels and issue state are observed during collection, not reconstructed historical state; API reads are not atomic.",
            "First external human comment is a response proxy, not a maintainer acknowledgement, resolution or SLA.",
            "Medians include responded issues only; unanswered and unknown counts must be read alongside them.",
            "Closed issues can have no comment; linked PRs, reactions, discussions and private reports are not measured.",
            "Only issues created in this window are included, so aged-open counts are not the entire historical backlog.",
            "Security-labelled issues are excluded; these data cannot establish vulnerability response times.",
        ],
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo", required=True, help="Public GitHub owner/repository")
    parser.add_argument("--since", required=True, help="Inclusive creation date, YYYY-MM-DD (UTC)")
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    try:
        if not re.fullmatch(r"[\w.-]+/[\w.-]+", args.repo):
            raise ValueError("Expected owner/repository")
        if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", args.since):
            raise ValueError("Expected YYYY-MM-DD")
        since = datetime.strptime(args.since, "%Y-%m-%d").replace(tzinfo=timezone.utc)
        as_of = datetime.now(timezone.utc)
        if since > as_of:
            raise ValueError("Creation date cannot be in the future")
        issues = collect(args.repo, since, as_of)
        report = make_report(issues, since, as_of, args.repo)
    except (ValueError, KeyError, OSError, subprocess.CalledProcessError) as exc:
        parser.exit(1, "Collection failed; no report written: {}\n".format(exc))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report["summary"], indent=2))


if __name__ == "__main__":
    main()
