// Licensed to the Apache Software Foundation (ASF) under one or more
// contributor license agreements.  See the NOTICE file distributed with
// this work for additional information regarding copyright ownership.
// The ASF licenses this file to You under the Apache License, Version 2.0
// (the "License"); you may not use this file except in compliance with
// the License.  You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
import test from "node:test";
import assert from "node:assert/strict";
import { chmodSync, existsSync, mkdtempSync, rmSync, statSync, symlinkSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { execFile } from "node:child_process";
import { promisify } from "node:util";

const execute = promisify(execFile);
const cli = fileURLToPath(new URL("../dist/cli.js", import.meta.url));
const fixture = fileURLToPath(new URL("./contract/r11/examples/invocations/profile.create.json", import.meta.url));

function sandbox(t) {
  const root = mkdtempSync(join(tmpdir(), "seata-profiles-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const state = join(root, "private state");
  async function run(args, expectedExit = 0) {
    const child = await execute(process.execPath, [cli, ...args], {
      env: { ...process.env, SEATA_AI_STATE_DIR: state }, timeout: 15000,
    }).catch(error => error);
    if (expectedExit !== null) assert.equal(child.code ?? 0, expectedExit, child.stderr || child.stdout);
    return JSON.parse(child.code ? child.stderr : child.stdout);
  }
  return { state, run };
}

test("profile selection survives renames; only one writer can use a revision", async t => {
  const { state, run } = sandbox(t);
  const caps = () => run(["capabilities", "profile.create"]);
  assert.equal((await caps()).data.runtime.storage_safe, "not_evaluated");
  assert.equal(existsSync(state), false);
  const created = (await run(["invoke", "--file", fixture])).data.profile;
  assert.equal(statSync(state).mode & 0o777, 0o700);
  assert.equal(statSync(join(state, "state.db")).mode & 0o777, 0o600);
  assert.equal((await caps()).data.runtime.storage_safe, "available");
  assert.equal((await run(["invoke", "--file", fixture], 8)).error.subtype, "profile_exists");
  await run(["profile", "use", "--name", "prod"]);
  const updated = ["profile", "update", "--name", "prod", "--expected-revision", "1", "--patch", '{"name":"prod"}'];
  const results = await Promise.all([run(updated, null), run(updated, null)]);
  assert.equal(results.filter(r => r.ok).length, 1, JSON.stringify(results));
  assert.equal(results.find(r => !r.ok).error.subtype, "state_changed");
  assert.equal((await run(updated, 8)).error.subtype, "state_changed");
  const rename = ["profile", "update", "--name", "prod", "--expected-revision", "2", "--patch", '{"name":"east"}'];
  const renamed = (await run(rename)).data.profile;
  assert.equal(renamed.profile_id, created.profile_id);
  assert.equal(renamed.revision, 3);
  const listing = (await run(["profile", "list"])).data;
  assert.equal(listing.current_profile, "east");
  assert.deepEqual(listing.profiles, [renamed]);
  const del = ["profile", "delete", "--name", "east", "--expected-revision"];
  assert.equal((await run([...del, "2.99999999999999999"], 2)).error.subtype, "unsafe_integer");
  assert.equal((await run([...del, "2"], 8)).error.subtype, "state_changed");
  assert.equal((await run([...del, "3.0"])).data.deleted_profile_id, created.profile_id);
  assert.deepEqual((await run(["profile", "list"])).data, { profiles: [], current_profile: null });
  assert.equal((await run(["profile", "get", "--name", "east"], 3)).error.subtype, "profile_not_found");
});

test("profile storage refuses shared directories and linked database files", async t => {
  const { state, run } = sandbox(t);
  await run(["profile", "list"]);
  chmodSync(state, 0o755);
  assert.equal((await run(["profile", "list"], 6)).error.subtype, "store_unsafe");
  const caps = (await run(["capabilities", "profile.create"])).data;
  assert.equal(caps.commands[0].status, "unavailable");
  chmodSync(state, 0o700);
  rmSync(join(state, "state.db"));
  symlinkSync(join(state, "missing"), join(state, "state.db"));
  assert.equal((await run(["profile", "list"], 6)).error.subtype, "unsafe_path");
  assert.equal(existsSync(join(state, "missing")), false);
});

test("only an explicitly accepted development profile can use loopback HTTP", async t => {
  const { run } = sandbox(t);
  const config = {
    name: "local", environment: "development", target: { namespace: "public", cluster: "default" },
    management: { console_endpoint: "http://127.0.0.1:7091", compatibility_id: "test" },
  };
  const create = () => ["profile", "create", "--config", JSON.stringify(config)];
  assert.equal((await run(create(), 6)).error.subtype, "trust_required");
  config.environment = "production";
  assert.equal((await run([...create(), "--accept-target", "true"], 6)).error.subtype, "trust_required");
  config.environment = "development";
  const accepted = (await run([...create(), "--accept-target", "true"])).data.trust;
  assert.equal(accepted.state, "accepted");
  assert.match(accepted.accepted_target_digest, /^sha256:[0-9a-f]{64}$/);
});
