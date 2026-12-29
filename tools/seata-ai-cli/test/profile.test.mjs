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
import { chmodSync, existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { DatabaseSync } from "node:sqlite";
import { StateStore } from "../dist/adapter/statestore/client.js";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { execFile, spawn } from "node:child_process";
import { darwinAclFree, isDarwinApfs, PrivateDirectory } from "../dist/platform/private-directory.js";
import { promisify } from "node:util";

const execute = promisify(execFile);
const cli = fileURLToPath(new URL("../dist/cli.js", import.meta.url));
const fixture = fileURLToPath(new URL("./contract/r11/examples/invocations/profile.create.json", import.meta.url));

function sandbox(t) {
  const root = mkdtempSync(join(tmpdir(), "seata-profiles-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const state = join(root, "private state");
  async function run(args, expectedExit = 0, options = {}) {
    const child = await execute(process.execPath, [cli, ...args], {
      env: { ...process.env, SEATA_AI_STATE_DIR: state },
      timeout: 15000,
      ...options,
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

test("capabilities checks existing ancestors without creating the missing path", async t => {
  const { state, run } = sandbox(t);
  mkdirSync(state);
  chmodSync(state, 0o777);
  const options = { env: { ...process.env, SEATA_AI_STATE_DIR: join(state, "missing", "leaf") } };
  const caps = (await run(["capabilities", "profile.list"], 0, options)).data;
  assert.equal(caps.commands[0].status, "unavailable");
  assert.equal(caps.runtime.storage_safe, "unavailable");
  assert.equal((await run(["profile", "list"], 6, options)).error.subtype, "store_unsafe");
  assert.equal(existsSync(join(state, "missing")), false);
});

test("concurrent first opens share one store", async t => {
  const { run } = sandbox(t);
  const results = await Promise.all(Array.from({ length: 6 }, () => run(["profile", "list"])));
  for (const result of results) assert.deepEqual(result.data.profiles, []);
});

test("concurrent first writes survive initialization in one database", async t => {
  const { run } = sandbox(t);
  const config = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  const requests = Array.from({ length: 6 }, (_, index) => ({ ...config, name: "profile-" + index }));
  const results = await Promise.all(requests.map(input =>
    run(["profile", "create", "--config", JSON.stringify(input)])));
  const listing = (await run(["profile", "list"])).data;
  assert.deepEqual(listing.profiles.map(item => item.profile_id), results.map(item => item.data.profile.profile_id));
  assert.equal(new Set(listing.profiles.map(item => item.revision)).size, requests.length);
});

test("the next process can initialize after a crash during schema creation", async t => {
  const { state, run } = sandbox(t);
  const worker = new URL("../dist/adapter/statestore/worker.js", import.meta.url);
  const interrupt = "data:text/javascript," + encodeURIComponent(`
    import { DatabaseSync } from "node:sqlite";
    const exec = DatabaseSync.prototype.exec;
    DatabaseSync.prototype.exec = function(sql) {
      const result = exec.call(this, sql);
      if (sql.includes("CREATE TABLE store_meta")) process.kill(process.pid, "SIGKILL");
      return result;
    };
  `);
  await assert.rejects(execute(process.execPath, ["-e", `
    const { Worker } = require("node:worker_threads");
    const worker = new Worker(new URL(process.argv[1]), {
      workerData: { directory: process.argv[2] }, execArgv: ["--import", process.argv[3]],
    });
    worker.on("message", () => process.exit(1));
    worker.postMessage({ id: 1, op: "profile.list", args: {}, deadline: performance.now() + 10000 });
  `, worker.href, state, interrupt], { timeout: 15000 }), { signal: "SIGKILL" });
  assert.equal(existsSync(join(state, "state.db")), false);
  assert.equal(existsSync(join(state, "state.db-journal")), false);
  const created = (await run(["invoke", "--file", fixture])).data.profile;
  const saved = (await run(["profile", "get", "--name", created.name])).data.profile;
  assert.deepEqual(saved, created);
});

test("an empty database with an initialization journal waits for rollback", async t => {
  const { state, run } = sandbox(t);
  mkdirSync(state, { mode: 0o700 });
  const path = join(state, "state.db");
  writeFileSync(path, "", { mode: 0o600 });
  const db = new DatabaseSync(path);
  try {
    db.exec("BEGIN IMMEDIATE");
    db.exec(readFileSync(new URL("../api/store/schema.sql", import.meta.url), "utf8"));
    assert.equal(statSync(path).size, 0);
    const journal = readFileSync(path + "-journal");
    assert.equal((await run(["profile", "list", "--timeout-ms", "1000"], 8)).error.subtype, "store_busy");
    assert.deepEqual(readFileSync(path + "-journal"), journal);
    const pending = run(["profile", "list", "--timeout-ms", "5000"]);
    const timer = setTimeout(() => db.exec("ROLLBACK"), 700);
    try { assert.deepEqual((await pending).data.profiles, []); }
    finally { clearTimeout(timer); }
  } finally { db.close(); }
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
  config.policy = { require_https: true };
  assert.equal((await run([...create(), "--accept-target", "true"], 6)).error.subtype, "trust_required");
  delete config.policy;
  const created = (await run([...create(), "--accept-target", "true"])).data;
  assert.equal(created.profile.policy.require_https, false);
  const accepted = created.trust;
  assert.equal((await run(["profile", "update", "--name", "local", "--expected-revision", "1",
    "--accept-target", "true", "--patch", '{"policy":{"require_https":true}}'], 6)).error.subtype, "trust_required");
  assert.equal(accepted.state, "accepted");
  assert.match(accepted.accepted_target_digest, /^sha256:[0-9a-f]{64}$/);
  const renamed = await run(["profile", "update", "--name", "local", "--expected-revision", "1",
    "--patch", '{"name":"local-dev"}']);
  assert.deepEqual(renamed.data.profile.trust, accepted);
  assert.equal((await run(["profile", "update", "--name", "local-dev", "--expected-revision", "2",
    "--patch", '{"target":{"namespace":"other","cluster":"default"}}'], 6)).error.subtype, "trust_required");
});

test("a retained HTTPS requirement also covers the Naming endpoint", async t => {
  const { run } = sandbox(t);
  const config = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  config.environment = "development";
  const created = (await run(["profile", "create", "--config", JSON.stringify(config)])).data.profile;
  assert.equal(created.policy.require_https, true);
  const management = { ...created.management, naming_endpoint: "http://localhost:7091" };
  const update = ["profile", "update", "--name", created.name, "--expected-revision",
    String(created.revision), "--accept-target", "true", "--patch"];
  assert.equal((await run([...update, JSON.stringify({ management })], 6)).error.subtype, "trust_required");
  const result = await run([...update, JSON.stringify({ management, policy: { require_https: false } })]);
  assert.equal(result.data.profile.management.naming_endpoint, management.naming_endpoint);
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

test("management round trips retain private CA and path until explicitly changed", async t => {
  const { state, run } = sandbox(t);
  const config = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  config.management.ca_ref = "custom.pem";
  config.management.console_endpoint += "/api///";
  config.management.naming_endpoint += "/naming/";
  await run(["profile", "create", "--config", JSON.stringify(config)]);
  for (const reset of [false, false, true]) {
    const { management, revision } = (await run(["profile", "get", "--name", config.name])).data.profile;
    assert.ok(!Object.hasOwn(management, "ca_ref"));
    if (reset) management.ca_ref = "system";
    const updated = (await run(["profile", "update", "--name", config.name, "--expected-revision",
      String(revision), "--patch", JSON.stringify({ management })])).data.profile;
    assert.equal(updated.management.console_endpoint, config.management.console_endpoint);
    assert.equal(updated.management.naming_endpoint, config.management.naming_endpoint);
    assert.ok(!Object.hasOwn(updated.management, "ca_ref"));
    const db = new DatabaseSync(join(state, "state.db"), { readOnly: true });
    try {
      const row = db.prepare("SELECT config_json FROM profiles WHERE name=?").get(config.name);
      assert.equal(JSON.parse(row.config_json).management.ca_ref, reset ? "system" : "custom.pem");
    } finally { db.close(); }
  }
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

test("refusing a foreign hot journal does not recover or remove it", async t => {
  const { run, state } = sandbox(t);
  mkdirSync(state, { mode: 0o700 });
  const path = join(state, "state.db");
  // Spill dirty pages, then exit without closing SQLite or rolling back.
  await execute(process.execPath, ["-e", `
    const db = new (require("node:sqlite").DatabaseSync)(process.argv[1]);
    db.exec("PRAGMA journal_mode=DELETE; PRAGMA cache_size=5; " +
      "CREATE TABLE inventory(data BLOB); INSERT INTO inventory VALUES(zeroblob(262144)); " +
      "BEGIN IMMEDIATE; UPDATE inventory SET data=randomblob(262144)");
    process.exit(0);
  `, path]);
  const journal = path + "-journal";
  for (const file of [path, journal]) chmodSync(file, 0o600);
  const before = readFileSync(path), rollback = readFileSync(journal);
  assert.equal(rollback.subarray(0, 8).toString("hex"), "d9d505f920a163d7");
  assert.equal((await run(["profile", "list"], 6)).error.subtype, "store_unsafe");
  assert.deepEqual(readFileSync(journal), rollback);
  assert.deepEqual(readFileSync(path), before);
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

test("policy patches preserve omitted fields and keep proxy validation atomic", async t => {
  const { run } = sandbox(t);
  const config = JSON.parse(readFileSync(fixture, "utf8")).input.config;
  config.management.console_endpoint = "https://console.example.com/api///";
  config.management.naming_endpoint = "https://naming.example.com/api//";
  config.policy = { storage_policy: "protected_file", allow_selector_only_high_risk: true };
  config.management.proxy_mode = "explicit";
  config.management.proxy_endpoint = "https://proxy.example.test:8443";
  const created = (await run(["profile", "create", "--config", JSON.stringify(config)])).data.profile;
  const patch = (revision, value, exit = 0) => run([
    "profile", "update", "--name", created.name, "--expected-revision", String(revision),
    "--patch", JSON.stringify(value),
  ], exit);
  assert.equal(created.management.console_endpoint, config.management.console_endpoint);
  assert.equal(created.management.naming_endpoint, config.management.naming_endpoint);
  const updated = (await patch(created.revision, { policy: { allow_selector_only_high_risk: false } })).data.profile;
  assert.deepEqual(updated.policy, {
    storage_policy: "protected_file", allow_selector_only_high_risk: false, require_https: true,
  });
  assert.deepEqual(updated.management, created.management);
  assert.equal(updated.revision, created.revision + 1);

  const badPolicy = await patch(updated.revision, { policy: { require_https: false } }, 6);
  assert.equal(badPolicy.error.subtype, "trust_required");
  const badProxy = await patch(updated.revision, {
    management: { ...config.management, proxy_endpoint: "https://proxy.example.test/path" },
  }, 2);
  assert.equal(badProxy.error.subtype, "invalid_proxy_endpoint");
  const saved = (await run(["profile", "get", "--name", created.name])).data.profile;
  assert.deepEqual(saved, updated);
});

test("cancel a CLI operation without waiting for a blocked worker's close RPC", async t => {
  const { run, state } = sandbox(t);
  await run(["profile", "list"]);
  const db = new DatabaseSync(join(state, "state.db"));
  db.exec("PRAGMA locking_mode=EXCLUSIVE; BEGIN EXCLUSIVE");
  // Signal only once the CLI has posted the request (and installed its handler).
  const preload = "data:text/javascript," + encodeURIComponent(`
    import { Worker, isMainThread } from "node:worker_threads";
    if (isMainThread) {
      const post = Worker.prototype.postMessage;
      Worker.prototype.postMessage = function(message, ...args) {
        const result = post.call(this, message, ...args);
        if (message.op === "profile.list") process.send("profile-dispatched");
        return result;
      };
    }
  `);
  try {
    for (const signal of ["SIGINT", "SIGTERM"]) {
      const result = await new Promise((resolve, reject) => {
        const child = spawn(process.execPath, ["--import", preload, cli, "profile", "list"], {
          env: { ...process.env, SEATA_AI_STATE_DIR: state },
          stdio: ["ignore", "pipe", "pipe", "ipc"],
        });
        let stdout = "", stderr = "", started = 0;
        let timer = setTimeout(() => child.kill("SIGKILL"), 15000);
        child.stdout.setEncoding("utf8").on("data", chunk => { stdout += chunk; });
        child.stderr.setEncoding("utf8").on("data", chunk => { stderr += chunk; });
        child.on("message", message => {
          if (message !== "profile-dispatched" || started) return;
          started = performance.now();
          child.kill(signal);
          clearTimeout(timer);
          timer = setTimeout(() => child.kill("SIGKILL"), 1800);
        });
        child.on("error", error => { clearTimeout(timer); reject(error); });
        child.on("close", (code, killedBy) => {
          clearTimeout(timer);
          resolve({ code, killedBy, stdout, stderr, started });
        });
      });
      assert.ok(result.started, "CLI never posted the request");
      assert.equal(result.killedBy, null, result.stderr);
      assert.equal(result.code, 11, result.stderr);
      assert.equal(result.stdout, "");
      assert.equal(JSON.parse(result.stderr).error.subtype, "context_cancelled");
    }
  } finally {
    db.close();
  }
  assert.deepEqual((await run(["profile", "list"])).data.profiles, []);
});

test("version and capabilities degrade within the supplied storage budget", async t => {
  const { run, state } = sandbox(t);
  await run(["profile", "list"]);
  assert.match((await run(["version"])).data.state_store_id, /^[a-zA-Z0-9_-]+$/);
  const db = new DatabaseSync(join(state, "state.db"));
  db.exec("PRAGMA locking_mode=EXCLUSIVE; BEGIN EXCLUSIVE");
  try {
    const [version, capabilities] = await Promise.all([
      run(["version", "--timeout-ms", "1000"], 0, { timeout: 5000 }),
      run(["capabilities", "profile.list", "--timeout-ms", "1000"], 0, { timeout: 5000 }),
    ]);
    assert.equal(version.data.state_store_id, null);
    assert.equal(capabilities.data.runtime.storage_safe, "unavailable");
    assert.equal(capabilities.data.commands[0].reason_code, "private_storage_unavailable");
  } finally {
    db.close();
  }
});

test("an empty state directory does not inspect the working directory", async t => {
  const { run, state } = sandbox(t);
  await run(["profile", "list"]);
  // This working directory is itself a valid store. resolve("") must not
  // accidentally report it as the explicitly configured state directory.
  const options = { cwd: state, env: { ...process.env, SEATA_AI_STATE_DIR: "" } };
  assert.equal((await run(["version"], 0, options)).data.state_store_id, null);
  const caps = (await run(["capabilities", "profile.list"], 0, options)).data;
  assert.equal(caps.runtime.storage_safe, "unavailable");
  assert.equal((await run(["profile", "list"], 6, options)).error.subtype, "unsafe_path");
});

test("the Darwin filesystem probe checks APFS by system-tool status, failing closed", () => {
  const path = "/private/tmp/state with spaces";
  const response = result => (command, args, options) => {
    assert.equal(command, "/bin/df");
    assert.deepEqual(args, ["-T", "apfs", path]);
    assert.equal(options.stdio, "ignore");
    assert.ok(options.timeout > 0);
    assert.ok(!options.shell);
    return result;
  };
  assert.equal(isDarwinApfs(path, response({ status: 0 })), true);
  assert.equal(isDarwinApfs(path, response({ status: 1 })), false);
  assert.equal(isDarwinApfs(path, response({ status: null, error: new Error("timed out") })), false);
  assert.equal(isDarwinApfs("relative", () => assert.fail("invalid path was probed")), false);
});

test("Darwin private storage rejects ACLs and inconclusive listings", () => {
  const path = "/private/tmp/private state";
  const line = "drwx------  2 501 20 64 Dec  1 12:00 " + path + "\n";
  const check = (stdout, extra = {}) => darwinAclFree(path, (command, args, options) => {
    assert.equal(command, "/bin/ls");
    assert.deepEqual(args, ["-ldne", path]);
    assert.ok(options.timeout > 0);
    return { status: 0, stdout, stderr: "", ...extra };
  });
  assert.ok(check(line));
  assert.ok(check(line.replace("  2", "@ 2")));
  assert.ok(!check(line.replace("  2", "+ 2")));
  assert.ok(!check(line.replace("  2", "@ 2") + " 0: group:everyone allow list\n"));
  assert.ok(!check(""));
  assert.ok(!check(line, { stderr: "permission denied" }));
  assert.ok(!check(line, { status: null, error: new Error("timeout") }));
});

test("Darwin checks ancestor ACLs during traversal and revalidation", {
  skip: process.platform !== "darwin",
}, async t => {
  const { state, run } = sandbox(t);
  mkdirSync(state, { mode: 0o755 });
  const leaf = join(state, "nested", "private");
  const options = { env: { ...process.env, SEATA_AI_STATE_DIR: leaf } };
  await execute("/bin/chmod", ["+a", "everyone deny delete", state]);
  await execute("/bin/chmod", ["+a", "everyone allow list,search", state]);
  const directory = new PrivateDirectory(leaf);
  try {
    directory.assertCurrent();
    await execute("/bin/chmod", ["+a", "everyone allow delete_child", state]);
    assert.equal(statSync(state).mode & 0o022, 0);
    assert.throws(() => directory.assertCurrent(), { subtype: "store_unsafe" });
    assert.equal((await run(["profile", "list"], 6, options)).error.subtype, "store_unsafe");
    assert.equal((await run(["capabilities"], 0, options)).data.runtime.storage_safe, "unavailable");
    assert.equal(existsSync(join(leaf, "state.db")), false);
  } finally {
    directory.close();
    await execute("/bin/chmod", ["-N", state]);
  }
});

test("Darwin ACL grants make the directory, database and sidecars unsafe", {
  skip: process.platform !== "darwin",
}, async t => {
  const { state, run } = sandbox(t);
  await run(["profile", "list"]);
  for (const suffix of ["", "state.db", "state.db-journal", "state.db-wal", "state.db-shm"]) {
    const path = join(state, suffix);
    const sidecar = suffix.startsWith("state.db-");
    if (sidecar) writeFileSync(path, "", { mode: 0o600 });
    await execute("/bin/chmod", ["+a", "everyone allow " + (suffix ? "read" : "list"), path]);
    try {
      assert.equal(statSync(path).mode & 0o077, 0);
      assert.equal((await run(["profile", "list"], 6)).error.subtype, "store_unsafe");
      const caps = await run(["capabilities", "profile.create"]);
      assert.equal(caps.data.runtime.storage_safe, "unavailable");
    } finally {
      await execute("/bin/chmod", ["-N", path]);
      if (sidecar) rmSync(path);
    }
  }
});
