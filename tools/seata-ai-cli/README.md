<!--
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements. See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License. You may obtain a copy of the License at

http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Seata AI CLI

The Seata AI CLI development package provides command discovery, validated JSON
invocation, structured output, and local connection profiles for scripts and agents.

Use Node.js 22.13 or later in the 22 series, or 24.19 or later in the 24 series.

```sh
npm ci --ignore-scripts
npm run build
node dist/cli.js --help
node dist/cli.js schema system.version
node dist/cli.js capabilities
```

Use `invoke` with a JSON request from stdin, or pass `--file <path>` to read
only that file. The same command validation applies to typed arguments and JSON
input. Run `node dist/cli.js schema system.invoke` for the JSON request schema.

```sh
printf '%s\n' '{"protocol_version":"0.1","contract_revision":"R9","command":"system.version","context":{},"input":{},"options":{}}' |
  node dist/cli.js invoke
```

The build generates the registry and packaged schemas from
`src/command/contracts.json`. The public `system.invoke` schema is composed from
the registered commands. The per-command fixtures in `test/contract/r11` check
the generated contract independently. The generated `api/` and `schemas/`
directories are excluded from Git.

### Local profiles

On Linux or macOS, use `profile create` to save a named management endpoint and
target. Profile commands work offline. The SQLite database lives under
`~/.seata-ai`; set `SEATA_AI_STATE_DIR` to use a different private directory.
The directory must be owned by the current user with no group or other access,
on a supported local filesystem (APFS on macOS, checked using the system
`/bin/df`). On macOS, the CLI checks the parent directories for ACLs that
allow changes to the path. The private directory and database files must
have no extended ACLs.

The first profile command builds the database in a private temporary file
and publishes it as `state.db` after the schema transaction commits. If the
process stops before publication, the next profile command can start again.

```sh
node dist/cli.js invoke --file test/contract/r11/examples/invocations/profile.create.json
node dist/cli.js profile use --name prod
node dist/cli.js profile list
node dist/cli.js profile get --name prod
```

Pass the revision returned by `profile get` as `--expected-revision` to
`profile update` or `profile delete`. Each creation or update gets a new number
from the store. Recreating a name does not make an old revision valid again;
changes to other profiles leave this profile's revision untouched.
Renaming a profile preserves its target and trust status.

`profile list` returns the name, ID, environment and revision of each profile,
with the current selection from the same snapshot. Use `profile get` for details.
An update replaces the supplied `management` or `target` object and merges
`policy` by field. The private CA reference is omitted from responses and
preserved when omitted from `management`. Set `ca_ref` to `system` to reset it.
Console and Naming URLs retain non-root paths, including trailing slashes.

HTTP management endpoints require a development profile, a loopback host
and explicit target acceptance. For that exception, a new profile defaults
to `require_https: false`. An explicit or retained `require_https: true`
rejects HTTP even with target acceptance. Production requires HTTPS.

Run `npm test` for the protocol tests. With Python 3.11 or newer, install the
dependencies in `test/requirements.txt` and run `npm run check` to include
independent contract validation and installation from the packed tarball.
