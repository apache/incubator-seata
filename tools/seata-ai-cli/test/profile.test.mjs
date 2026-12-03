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
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, symlinkSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { StateStore } from "../dist/adapter/statestore/client.js";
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
  assert.deepEqual(listing.profiles, [{ name: "east", profile_id: created.profile_id,
    revision: renamed.revision, environment: renamed.environment }]);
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
  const renamed = await run(["profile", "update", "--name", "local", "--expected-revision", "1",
    "--patch", '{"name":"local-dev"}']);
  assert.deepEqual(renamed.data.profile.trust, accepted);
  assert.equal((await run(["profile", "update", "--name", "local-dev", "--expected-revision", "2",
    "--patch", '{"target":{"namespace":"other","cluster":"default"}}'], 6)).error.subtype, "trust_required");
});

test("renaming preserves HTTPS trust; changing the target requires a fresh acceptance", async t => {
  const { run } = sandbox(t);
  for (const accepted of [true, false]) {
    const name = accepted ? "approved" : "pending";
    const config = { name, environment: "production", target: { namespace: "public", cluster: "default" },
      management: { console_endpoint: "https://console.example.com/api///", compatibility_id: "test" } };
    const created = (await run(["profile", "create", "--config", JSON.stringify(config),
      "--accept-target", String(accepted)])).data.profile;
    const newName = name + "-renamed";
    await run(["profile", "update", "--name", name, "--expected-revision", String(created.revision),
      "--patch", JSON.stringify({ name: newName })]);
    const saved = (await run(["profile", "get", "--name", newName])).data.profile;
    assert.deepEqual(saved, { ...created, name: newName, revision: created.revision + 1 });
    const changed = await run(["profile", "update", "--name", newName, "--expected-revision", String(saved.revision),
      "--patch", JSON.stringify({ name: "changed-" + name, target: { namespace: "other", cluster: "default" } })]);
    assert.deepEqual(changed.data.profile.trust, { state: "unverified", accepted_target_digest: null });
  }
});

test("old revisions cannot update or delete a reused name", async t => {
  const { run } = sandbox(t);
  const create = () => run(["invoke", "--file", fixture]);
  const original = (await create()).data.profile;
  const oldRevision = String(original.revision);
  const staleDelete = ["profile", "delete", "--name", "prod", "--expected-revision", oldRevision];
  await run(staleDelete);
  const replacement = (await create()).data.profile;
  assert.notEqual(replacement.profile_id, original.profile_id);
  assert.ok(replacement.revision > original.revision);
  assert.equal((await run(staleDelete, 8)).error.subtype, "state_changed");
  assert.equal((await run(["profile", "update", "--name", "prod", "--expected-revision", oldRevision,
    "--patch", '{"name":"old"}'], 8)).error.subtype, "state_changed");
  const other = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  other.name = "other";
  await run(["profile", "create", "--config", JSON.stringify(other)]);
  const renamed = (await run(["profile", "update", "--name", "prod", "--expected-revision",
    String(replacement.revision), "--patch", '{"name":"east"}'])).data.profile;
  assert.ok(renamed.revision > replacement.revision + 1);
  const again = (await create()).data.profile;
  assert.ok(again.revision > renamed.revision);
  assert.deepEqual((await run(["profile", "get", "--name", "east"])).data.profile, renamed);
});

test("normalized endpoints are validated before committing a create or update", async t => {
  const { run } = sandbox(t);
  const config = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  const original = config.management.console_endpoint;
  config.management.console_endpoint = "https://127.1/".padEnd(2048, "a");
  const invalid = await run(["profile", "create", "--config", JSON.stringify(config)], 2);
  assert.equal(invalid.error.subtype, "schema_violation");
  assert.deepEqual((await run(["profile", "list"])).data.profiles, []);
  const created = (await run(["invoke", "--file", fixture])).data.profile;
  await run(["profile", "update", "--name", created.name, "--expected-revision", String(created.revision),
    "--patch", JSON.stringify({ management: config.management })], 2);
  const saved = (await run(["profile", "get", "--name", created.name])).data.profile;
  assert.equal(saved.management.console_endpoint, original);
  assert.equal(saved.revision, created.revision);
});

test("public responses omit CA references and an unrelated patch preserves the stored reference", async t => {
  const { run, state } = sandbox(t);
  const config = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  const reference = "/private/example/local-ca.pem";
  config.management.ca_ref = reference;
  const created = await run(["profile", "create", "--config", JSON.stringify(config)]);
  const updated = await run(["profile", "update", "--name", config.name, "--expected-revision",
    String(created.data.profile.revision), "--patch", '{"target":{"namespace":"new","cluster":"default"}}']);
  for (const result of [created, updated, await run(["profile", "get", "--name", config.name]),
    await run(["profile", "list"])]) assert.ok(!JSON.stringify(result).includes(reference));
  assert.ok(!Object.hasOwn(updated.data.profile.management, "ca_ref"));
  const db = new DatabaseSync(join(state, "state.db"), { readOnly: true });
  try {
    const saved = db.prepare("SELECT config_json FROM profiles WHERE name=?").get(config.name);
    assert.equal(JSON.parse(saved.config_json).management.ca_ref, reference);
  } finally { db.close(); }
});

test("rejecting an unrelated SQLite database leaves its contents and journal mode unchanged", async t => {
  for (const version of [0, 1]) {
    const { run, state } = sandbox(t);
    mkdirSync(state, { mode: 0o700 });
    const path = join(state, "state.db");
    const db = new DatabaseSync(path);
    db.exec("CREATE TABLE inventory(id INTEGER); INSERT INTO inventory VALUES(42); PRAGMA user_version=" + version);
    db.close();
    chmodSync(path, 0o600);
    const before = readFileSync(path);
    assert.equal((await run(["profile", "list"], 6)).error.subtype, "store_unsafe");
    assert.deepEqual(readFileSync(path), before);
    assert.equal(existsSync(path + "-wal"), false);
  }
});

test("store waits for an exclusive SQLite lock and reports an exhausted lock budget", async t => {
  const { run, state } = sandbox(t);
  await run(["profile", "list"]);
  const db = new DatabaseSync(join(state, "state.db"));
  db.exec("PRAGMA locking_mode=EXCLUSIVE; BEGIN EXCLUSIVE");
  try {
    const locked = await run(["profile", "list", "--timeout-ms", "1000"], 8);
    assert.equal(locked.error.subtype, "store_busy");
    const waiting = run(["profile", "list", "--timeout-ms", "5000"]);
    const unlock = setTimeout(() => db.close(), 700);
    try { assert.deepEqual((await waiting).data.profiles, []); }
    finally { clearTimeout(unlock); }
  } finally { if (db.isOpen) db.close(); }
});

test("a writer waits across lock retries and updates the profile only once", async t => {
  const { run, state } = sandbox(t);
  const { profile } = (await run(["invoke", "--file", fixture])).data;
  const db = new DatabaseSync(join(state, "state.db"));
  db.exec("BEGIN IMMEDIATE");
  const release = setTimeout(() => db.exec("COMMIT"), 6500);
  try {
    const result = await run(["profile", "update", "--name", profile.name,
      "--expected-revision", String(profile.revision), "--patch", '{"name":"renamed"}', "--timeout-ms", "12000"]);
    assert.equal(result.data.profile.profile_id, profile.profile_id);
    assert.equal(result.data.profile.revision, profile.revision + 1);
    const saved = (await run(["profile", "get", "--name", "renamed"])).data.profile;
    assert.deepEqual(saved, result.data.profile);
  } finally {
    clearTimeout(release);
    db.close();
  }
});

test("listing a concurrently renamed selection returns a consistent snapshot", async t => {
  const { run, state } = sandbox(t);
  const { profile } = (await run(["invoke", "--file", fixture])).data;
  await run(["profile", "use", "--name", profile.name]);
  const reader = new StateStore(state);
  let done = false, reads = 0;
  const read = async () => {
    while (!done) {
      const listing = await reader.call("profile.list");
      assert.equal(listing.profiles[0].name, listing.current_profile);
      reads++;
    }
  };
  const rename = async () => {
    let current = profile;
    try {
      for (const name of ["east", "west", "prod"]) {
        current = (await run(["profile", "update", "--name", current.name, "--expected-revision",
          String(current.revision), "--patch", JSON.stringify({ name })])).data.profile;
      }
    } finally { done = true; }
  };
  try { await Promise.all([read(), rename()]); assert.ok(reads > 0); }
  finally { done = true; await reader.close(); }
});
