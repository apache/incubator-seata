// Licensed to the Apache Software Foundation (ASF) under one or more
// contributor license agreements. See the NOTICE file distributed with
// this work for additional information regarding copyright ownership.
// The ASF licenses this file to You under the Apache License, Version 2.0
// (the "License"); you may not use this file except in compliance with
// the License. You may obtain a copy of the License at
// http://www.apache.org/licenses/LICENSE-2.0
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
import test from "node:test";
import assert from "node:assert/strict";
import { DatabaseSync } from "node:sqlite";
import { randomUUID } from "node:crypto";
import { mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { CredentialStore } from "../dist/adapter/auth/credentials.js";
import { cleanupCredentials, recoverCredentials } from "../dist/adapter/auth/cleanup.js";
import { withAuthTimeout } from "../dist/adapter/auth/timeout.js";
import { PrivateDirectory } from "../dist/platform/private-directory.js";
import { StateStore } from "../dist/adapter/statestore/client.js";
import { profileConfig } from "../dist/app/profile.js";
import { authStatus } from "../dist/app/auth.js";

test("authentication deadlines cancel only their operation and release the timer on completion", async t => {
  t.mock.timers.enable({ apis: ["setTimeout"] });
  const parent = new AbortController();
  await withAuthTimeout(parent.signal, 250, async signal => {
    t.mock.timers.tick(249);
    assert.equal(signal.aborted, false);
    t.mock.timers.tick(1);
    assert.equal(signal.reason.subtype, "timeout");
    assert.equal(parent.signal.aborted, false);
  });
  const finished = await withAuthTimeout(parent.signal, 250, async signal => signal);
  t.mock.timers.tick(250);
  await withAuthTimeout(parent.signal, 250, async signal => {
    parent.abort();
    assert.equal(signal.reason, parent.signal.reason);
  });
  assert.equal(finished.aborted, false);
});

test("slow orphan backlog yields a pending warning within a small recovery budget", async t => {
  const root = await mkdtemp(join(tmpdir(), "seata-recovery-budget-"));
  const previousRoot = process.env.SEATA_AI_STATE_DIR;
  process.env.SEATA_AI_STATE_DIR = root;
  const originalDelete = CredentialStore.prototype.delete;
  let deletions = 0;
  CredentialStore.prototype.delete = async function (_ref, signal) {
    await delay(180, undefined, { signal });
    deletions++;
  };
  t.after(async () => {
    CredentialStore.prototype.delete = originalDelete;
    if (previousRoot === undefined) delete process.env.SEATA_AI_STATE_DIR;
    else process.env.SEATA_AI_STATE_DIR = previousRoot;
    await rm(root, { recursive: true, force: true });
  });
  const records = Array.from({ length: 4 }, () => ({ credential_ref: randomUUID(), flow_id: randomUUID(), provider: "protected_file" }));
  const calls = [];
  const store = { async call(op, args, signal) {
    signal?.throwIfAborted();
    calls.push({ op, args });
    if (op === "credential.cleanup.list") return { credentials: records, state_store_id: randomUUID() };
    if (op === "credential.cleanup.done" || op === "credential.cleanup.attempt") return {};
    throw new Error("unexpected store operation");
  } };
  const warnings = [];
  const started = performance.now();
  await recoverCredentials(store, AbortSignal.timeout(2000), warning => warnings.push(warning), 1000);
  const elapsed = performance.now() - started;
  assert.ok(elapsed < 500, `cleanup occupied ${elapsed} ms`);
  assert.ok(deletions < records.length);
  assert.deepEqual(warnings.map(w => w.code), ["credential_cleanup_pending"]);
  assert.deepEqual(calls[0], { op: "credential.cleanup.list", args: { reap_flows: true } });
});

test("cleanup defers deletion when acquiring the flow lock exhausts its budget", async t => {
  const root = await mkdtemp(join(tmpdir(), "seata-cleanup-lock-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const deadline = performance.now() + 10000;
  const lock = PrivateDirectory.prototype.lock;
  const acquire = t.mock.method(PrivateDirectory.prototype, "lock", function (name) {
    const fd = lock.call(this, name);
    // A synchronous lock can run past the deadline before the abort timer fires.
    t.mock.method(performance, "now", () => deadline);
    return fd;
  });
  const remove = t.mock.method(CredentialStore.prototype, "delete", async () => {});
  const record = { credential_ref: randomUUID(), flow_id: randomUUID(), provider: "protected_file" };
  const store = { deadline, async call(op) {
    if (op === "credential.cleanup.list") return { credentials: [record], state_store_id: randomUUID() };
    return {};
  } };
  assert.equal(await cleanupCredentials(store, new AbortController().signal, root), "pending");
  assert.equal(acquire.mock.callCount(), 1);
  assert.ok(Number.isInteger(acquire.mock.calls[0].result), "the flow lock must be acquired");
  assert.equal(remove.mock.callCount(), 0);
});

test("auth status returns its local result while slow owned credentials remain queued", async t => {
  const root = await mkdtemp(join(tmpdir(), "seata-auth-status-budget-"));
  const previousRoot = process.env.SEATA_AI_STATE_DIR;
  process.env.SEATA_AI_STATE_DIR = root;
  const store = new StateStore(root);
  const originalDelete = CredentialStore.prototype.delete;
  t.after(async () => {
    CredentialStore.prototype.delete = originalDelete;
    await store.close();
    if (previousRoot === undefined) delete process.env.SEATA_AI_STATE_DIR;
    else process.env.SEATA_AI_STATE_DIR = previousRoot;
    await rm(root, { recursive: true, force: true });
  });
  await store.call("profile.create", profileConfig({ name: "p", environment: "development",
    management: { console_endpoint: "http://127.0.0.1:9999", naming_endpoint: "http://127.0.0.1:9999",
      compatibility_id: "seata-src-41694e14" },
    target: { namespace: "public", cluster: "default" }, policy: { storage_policy: "protected_file" } }, true));
  const stateId = (await store.call("info")).state_store_id;
  const secrets = new CredentialStore(root, "protected_file", stateId);
  for (let i = 0; i < 4; i++) {
    const { flow } = await store.call("flow.create", { name: "p" });
    await store.call("flow.submit", { flow_id: flow.flow_id });
    const staged = await store.call("flow.stage", { flow_id: flow.flow_id, provider: "protected_file" });
    await secrets.put(staged.credential_ref, "Bearer SYNTHETIC_PENDING", AbortSignal.timeout(5000));
    await store.call("flow.fail", { flow_id: flow.flow_id, helper_instance_id: flow.helper_instance_id,
      reason: "helper_unavailable" });
  }
  const first = (await store.call("credential.cleanup.list")).credentials[0].credential_ref;
  const attempted = [];
  CredentialStore.prototype.delete = async function (ref, signal) {
    attempted.push(ref);
    if (ref === first) await delay(2000, undefined, { signal });
    await delay(250, undefined, { signal });
    return originalDelete.call(this, ref, signal);
  };
  const warnings = [];
  const status = await authStatus({ context: { profile: "p" }, options: { timeout_ms: 1500 }, input: { verify: false } },
    AbortSignal.timeout(1500), warning => warnings.push(warning));
  assert.equal(status.authenticated, false);
  assert.deepEqual(warnings.map(w => w.code), ["credential_cleanup_pending"]);
  const remaining = (await store.call("credential.cleanup.list")).credentials;
  assert.ok(remaining.length > 0);
  assert.equal(attempted[0], first);
  assert.notEqual(remaining[0].credential_ref, first, "a timed-out provider must not block later records");
});

test("recovery under a SQLite write lock leaves the caller's worker usable", async t => {
  const root = await mkdtemp(join(tmpdir(), "seata-recovery-lock-"));
  const store = new StateStore(root, 5000);
  t.after(async () => {
    await store.close();
    await rm(root, { recursive: true, force: true });
  });
  await store.call("profile.list");
  const db = new DatabaseSync(join(root, "state.db"));
  const warnings = [];
  try {
    db.exec("BEGIN IMMEDIATE");
    await recoverCredentials(store, AbortSignal.timeout(3000), warning => warnings.push(warning), 1000);
    assert.deepEqual(warnings.map(w => w.code), ["credential_cleanup_pending"]);
    assert.deepEqual((await store.call("profile.list")).profiles, []);
  } finally { db.close(); }
});
