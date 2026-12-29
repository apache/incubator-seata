<!--
    Licensed to the Apache Software Foundation (ASF) under one or more
    contributor license agreements.  See the NOTICE file distributed with
    this work for additional information regarding copyright ownership.
    The ASF licenses this file to You under the Apache License, Version 2.0
    (the "License"); you may not use this file except in compliance with
    the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
-->

# Public issue response evidence

Use the manually dispatched **Issue response evidence** workflow, or run locally with
Python 3.9+ and an authenticated GitHub CLI with read access:

```sh
python3 -B script/quality/issue_response_report.py \
  --repo apache/incubator-seata --since 2026-01-01 \
  --output issue-response-evidence.json
python3 -B -m unittest discover -s script/quality -p 'test_*.py'
```

The report is read-only: it does not comment, assign, label, close issues, or publish
private vulnerability information. No scheduled workflow is enabled. Collection failures
(including a comments count mismatch) fail the command rather than manufacturing an
empty successful report. Repository issues and their comments are fully paginated; the
collector does not use GitHub Search's capped results or confuse REST's updated-since
filter with an issue's creation date.

## Definitions

- The cohort is issues **created** on or after the requested UTC date, up to collection
  start. Open and closed issues are included; older backlog is not part of this cohort.
- Categories use current labels only. Confirmed `type: bug` and `type: bug-suspected`
  remain separate. Questions, features, documentation, discussions and enhancements
  have their own categories. Missing labels remain `unclassified`; conflicting labels
  are `ambiguous`. Titles and bodies are not used to guess classifications.
- Response means the first comment by another identifiable human. Reporter comments,
  Bot accounts and `[bot]` logins do not count. This measures community participation,
  not necessarily maintainer acknowledgement, a substantive answer or a fix.
- PRs, bot-authored issues and `Security`-labelled issues are excluded. No private
  advisory API is queried. Public issue metrics cannot establish security response times.
- Missing/deleted author identities yield `unknown` rather than a false unanswered
  result. An unknown comment author may hide an earlier response.
- Median response hours use **responded issues only**. Always show the total, responded,
  unanswered and unknown counts alongside the median. Null means no observations, not
  zero hours. The aged-open counts show the denominator and unanswered/unknown counts
  separately; the 30-day cutoff is an observation window, not a promised SLA.
- Closing an issue does not establish a response or resolution. Labels such as
  `closed: duplicate` or `closed: invalid` remain available in the per-issue rows.
  Linked PR activity, reactions and discussions are outside this metric.

The JSON retains issue URLs, labels, timestamps and the qualifying response URL for
review, but no titles or body text. Labels and state are observed at collection time;
API reads are not an atomic snapshot and the report does not reconstruct past labels
or reopening events. Retain the report and its timestamp when comparing periods.

## Using the evidence

Review unclassified and ambiguous items before drawing conclusions about bugs. Compare
like-for-like creation windows and categories, and inspect long-waiting issue links for
missing reproductions or existing fixes. Do not present the median as a community quality
score, or describe every closed issue as fixed. Any response-time target or change in
triage responsibilities should be discussed publicly with the community.

The issue forms can help classify new web reports; API-created and historical issues
can still be unclassified. The report deliberately does not retroactively relabel them.
