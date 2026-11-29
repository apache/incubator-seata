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

# Binary release license evidence

Run this check against the **actual combined binary tarball** that will be distributed,
after independently verifying its ASF SHA-512 sidecar and detached signature:

```sh
python3 -B script/release/verify_binary_licenses.py apache-seata-VERSION-incubating-bin.tar.gz \
  --json binary-license-evidence.json
```

The standard-library-only checker reads the archive without extracting it. It fails for
missing or empty root/component legal files, broken `see:licenses/...` references,
missing component dependency JARs, unreadable JAR metadata, or ambiguous archive paths.
A license reference is resolved relative to the LICENSE file containing it, so a copy
in another component does not hide a broken reference.

The JSON report identifies the inspected bytes with SHA-512 and records every shipped
JAR's path, all embedded Maven coordinates, legal-file names, and nested JARs requiring
separate inspection. Multiple `pom.properties` entries are retained: a shaded JAR must
not be identified using just the first entry. JARs without Maven metadata are reported
without guessing coordinates from their filenames. Only the exact Seata groups
`org.apache.seata` and `io.seata` are treated as project-owned when comparing declarations;
other ASF projects and other `io.*` groups still need review.

The source-archive-build workflow runs this checker on the rebuilt binary tarball and
uploads its JSON report with the build diagnostics. It does not download or silently
replace an already published release.

## Manual review still required

A successful structural check is **not** a license compatibility verdict. For each
component, reviewers must still:

1. Resolve missing/ambiguous Maven metadata and inspect nested or shaded dependencies.
   Compare the exact shipped versions to that component's LICENSE. Coordinate differences
   are review evidence, not automatic failures: Apache-licensed dependencies do not always
   require individual LICENSE entries.
2. Read the actual upstream license texts and relevant third-party NOTICE provisions.
   Classify licenses under the [ASF third-party license policy](https://www.apache.org/legal/resolved.html),
   checking Category B conditions and any dual-license choice individually.
3. Inspect bundled frontend code, fonts and other non-JAR assets, including license texts
   inside Console JARs. The inventory does not evaluate their license terms automatically.
4. Follow the [ASF licensing guide](https://www.apache.org/dev/licensing-howto.html)
   for the content actually distributed. Record evidence and unresolved questions for the
   release manager/PPMC; a corrected branch does not change old release bytes.

Keep the report with the release review evidence. If a published archive exposes a gap,
fix the corresponding repository packaging or declaration for a subsequent release;
do not overwrite the published archive or treat a main-branch check as release verification.

Run the focused tests with:

```sh
python3 -B -m unittest discover -s script/release -p 'test_*.py'
```
