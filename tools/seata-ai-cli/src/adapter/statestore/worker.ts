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
import { parentPort, workerData } from "node:worker_threads";
import { DatabaseSync, type SQLInputValue } from "node:sqlite";
import { closeSync, fstatSync, lstatSync, readSync, renameSync, statSync, unlinkSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { PrivateDirectory } from "../../platform/private-directory.js";
import { resource } from "../../resources.js";
import {
  type Obj,
  type Json,
  object,
  str,
  canonical,
  digest,
  parseJson,
} from "../../protocol/value.js";
import { CliError, safeError } from "../../protocol/error.js";

const port = parentPort;
if (!port) throw new Error("private worker");
let directory: PrivateDirectory | undefined;
let db: DatabaseSync | undefined;
let databaseFd: number | undefined;
let startupFailure: CliError | undefined;
let operationDeadline = 0;
const now = () => new Date().toISOString();
const lockWait = new Int32Array(new SharedArrayBuffer(Int32Array.BYTES_PER_ELEMENT));

function isLockError(error: unknown): boolean {
  return error instanceof Error && "errcode" in error && typeof error.errcode === "number" &&
    [5, 6].includes(error.errcode & 0xff);
}
function waitForLock<T>(attempt: () => T): T {
  for (;;) {
    try {
      return attempt();
    } catch (error) {
      if (!isLockError(error)) throw error;
      const remaining = operationDeadline - performance.now();
      if (remaining > 0) Atomics.wait(lockWait, 0, 0, Math.min(25, remaining));
      if (performance.now() >= operationDeadline) throw error;
    }
  }
}
function database(): DatabaseSync {
  if (!db)
    throw new CliError(
      "internal",
      "journal_failure",
      "StateStore is not open.",
    );
  return db;
}
function row(sql: string, ...args: SQLInputValue[]): Obj | undefined {
  const result = waitForLock(() => database().prepare(sql).get(...args));
  if (!result) return undefined;
  const json: Obj = {};
  for (const [k, v] of Object.entries(result)) {
    if (typeof v === "bigint" || v instanceof Uint8Array)
      throw new CliError(
        "internal",
        "journal_failure",
        "Unexpected stored value.",
      );
    json[k] = v;
  }
  return json;
}
function run(sql: string, ...args: SQLInputValue[]): void {
  database()
    .prepare(sql)
    .run(...args);
}
function tx<T>(body: () => T): T {
  budget();
  waitForLock(() => database().exec("BEGIN IMMEDIATE"));
  try {
    const result = body();
    budget();
    waitForLock(() => database().exec("COMMIT"));
    return result;
  } catch (error) {
    try {
      database().exec("ROLLBACK");
    } catch {
      // Preserve the original transaction error.
    }
    throw error;
  }
}
function budget(): void {
  const remaining = Math.floor(operationDeadline - performance.now());
  if (remaining <= 0)
    throw new CliError(
      "cancelled",
      "context_cancelled",
      "StateStore operation deadline expired; inspect durable state.",
    );
}
function nextProfileRevision(): number {
  const revision = database().prepare(
    "UPDATE store_meta SET profile_revision=profile_revision+1 WHERE singleton=1 AND profile_revision<2147483647 RETURNING profile_revision",
  ).get()?.profile_revision;
  if (typeof revision !== "number")
    throw new CliError("policy", "revision_limit", "Profile revision range exhausted.");
  return revision;
}
function schemaFingerprint(connection: DatabaseSync): string {
  const entries = waitForLock(() =>
    connection.prepare(
      "SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name",
    ).all(),
  );
  return digest(entries.map(object));
}
function unrecognizedStore(): CliError {
  return new CliError("policy", "store_unsafe", "Unrecognized or unsupported StateStore.");
}
// Even the first SQLite query can replay a hot journal. Check the fixed
// big-endian header fields on the verified descriptor before SQLite opens it.
// The schema, fingerprints and integrity are still checked on the live DB.
const applicationId = 0x53454154;
function checkStoreHeader(fd: number): void {
  const header = Buffer.alloc(100);
  const bytes = readSync(fd, header, 0, header.length, 0);
  if (bytes !== header.length || !header.subarray(0, 16).equals(Buffer.from("SQLite format 3\0")) ||
      header.readUInt32BE(60) !== 1 || header.readUInt32BE(68) !== applicationId)
    throw unrecognizedStore();
}

function createStore(path: string): void {
  const schema = resource("api/store/schema.sql").toString("utf8");
  const staging = new DatabaseSync(path);
  try {
    staging.exec("PRAGMA journal_mode=MEMORY; BEGIN IMMEDIATE");
    staging.exec(schema);
    staging.prepare(
      "INSERT INTO store_meta(singleton,state_store_id,schema_version,created_at) VALUES(1,?,1,?)",
    ).run(randomUUID(), now());
    staging.exec(`PRAGMA application_id=${applicationId}; PRAGMA user_version=1`);
    const put = staging.prepare("INSERT INTO local_settings VALUES(?,?)");
    put.run("ddl_digest", digest(schema));
    put.run("schema_fingerprint", schemaFingerprint(staging));
    staging.exec("COMMIT");
  } finally {
    staging.close();
  }
}

function initializeStore(dir: PrivateDirectory): void {
  const lockName = ".state-init.lock";
  const lockFd = dir.file(lockName);
  let lock: DatabaseSync | undefined;
  try {
    if (fstatSync(lockFd).size !== 0 || dir.checkAuxiliary(lockName)) throw unrecognizedStore();
    const guard = new DatabaseSync(dir.path + "/" + lockName);
    lock = guard;
    waitForLock(() => guard.exec("PRAGMA journal_mode=MEMORY"));
    waitForLock(() => guard.exec("BEGIN IMMEDIATE"));
    const path = dir.path + "/state.db";
    const empty = lstatSync(path, { throwIfNoEntry: false });
    if (empty) {
      if (empty.size !== 0 || !empty.isFile()) return;
      closeSync(dir.file("state.db", false));
      while (dir.checkAuxiliary()) {
        if (lstatSync(path).size !== 0) return;
        const remaining = operationDeadline - performance.now();
        if (remaining <= 0)
          throw new CliError("conflict", "store_busy", "StateStore initialization did not finish in time.");
        Atomics.wait(lockWait, 0, 0, Math.min(25, remaining));
      }
    }
    const name = ".state-init-" + randomUUID();
    const staging = dir.path + "/" + name;
    const fd = dir.file(name, "exclusive");
    const prepared = fstatSync(fd);
    try {
      createStore(staging);
      checkStoreHeader(fd);
      if (dir.checkAuxiliary()) throw unrecognizedStore();
      const source = lstatSync(staging);
      if (source.ino !== prepared.ino || source.dev !== prepared.dev || source.nlink !== 1)
        throw unrecognizedStore();
      const target = lstatSync(path, { throwIfNoEntry: false });
      if (target?.dev !== empty?.dev || target?.ino !== empty?.ino ||
          (target && (target.size !== 0 || target.nlink !== 1)))
        throw unrecognizedStore();
      budget();
      renameSync(staging, path);
    } finally {
      closeSync(fd);
      const remaining = lstatSync(staging, { throwIfNoEntry: false });
      if (remaining && remaining.ino === prepared.ino && remaining.dev === prepared.dev) unlinkSync(staging);
    }
  } finally {
    lock?.close();
    closeSync(lockFd);
  }
}
function storeError(error: unknown): CliError {
  if (isLockError(error))
    return new CliError("conflict", "store_busy", "StateStore is busy; another connection holds a lock.");
  return safeError(error);
}
function openStore(existing: boolean): void {
  if (startupFailure) throw startupFailure;
  if (db) return;
  directory = new PrivateDirectory(str(object(workerData).directory), !existing);
  const path = directory.path + "/state.db";
  if (!existing && !lstatSync(path, { throwIfNoEntry: false })?.size)
    initializeStore(directory);
  databaseFd = directory.file("state.db", false);
  directory.checkAuxiliary();
  checkStoreHeader(databaseFd);
  db = waitForLock(() => new DatabaseSync(path, {
    enableForeignKeyConstraints: true,
    enableDoubleQuotedStringLiterals: false,
    allowExtension: false,
  }));
  db.exec("PRAGMA busy_timeout=0");
  const before = fstatSync(databaseFd),
    after = statSync(path);
  if (before.ino !== after.ino || before.dev !== after.dev)
    throw new CliError(
      "policy",
      "store_unsafe",
      "Database identity changed while opening.",
    );
  budget();
  if (row("PRAGMA user_version")?.user_version !== 1 ||
      row("PRAGMA application_id")?.application_id !== applicationId ||
      row("SELECT schema_version FROM store_meta WHERE singleton=1")?.schema_version !== 1)
    throw unrecognizedStore();
  if (
    row("PRAGMA quick_check")?.quick_check !== "ok" ||
    row("PRAGMA foreign_key_check")
  )
    throw new CliError(
      "policy",
      "store_unsafe",
      "StateStore integrity check failed.",
    );
  if (
    row("SELECT value FROM local_settings WHERE key='ddl_digest'")?.value !==
    digest(resource("api/store/schema.sql").toString("utf8"))
  )
    throw new CliError(
      "policy",
      "store_unsafe",
      "StateStore contract differs from this build.",
    );
  if (
    row("SELECT value FROM local_settings WHERE key='schema_fingerprint'")
      ?.value !== schemaFingerprint(db)
  )
    throw new CliError(
      "policy",
      "store_unsafe",
      "StateStore tables, indexes or triggers changed.",
    );
  if (row("PRAGMA journal_mode")?.journal_mode !== "wal" &&
      row("PRAGMA journal_mode=WAL")?.journal_mode !== "wal")
    throw new CliError("policy", "store_unsafe", "SQLite WAL mode was not accepted.");
  waitForLock(() => database().exec("PRAGMA synchronous=FULL"));
  if (row("PRAGMA synchronous")?.synchronous !== 2 || row("PRAGMA foreign_keys")?.foreign_keys !== 1)
    throw new CliError("policy", "store_unsafe", "SQLite durability settings were not accepted.");
  directory.checkAuxiliary();
}
function profile(name: string): Obj {
  const result = row(
    "SELECT * FROM profiles WHERE name=? AND deleted_at IS NULL",
    name,
  );
  if (!result)
    throw new CliError(
      "config",
      "profile_not_found",
      "Profile does not exist.",
    );
  return result;
}
function decode(text: Json | undefined): Obj {
  return object(parseJson(Buffer.from(str(text)), false, 16 * 1024 * 1024));
}
function storedProfile(p: Obj): Obj {
  return { ...decode(p.config_json), profile_id: p.profile_id ?? null, revision: p.revision ?? null };
}
function publicProfile(p: Obj): Obj {
  const config = storedProfile(p);
  const { ca_ref, ...management } = object(config.management);
  return { ...config, management };
}
function profileList(): Obj {
  const profiles: Obj[] = [];
  let current: string | null = null;
  let bytes = 0;
  const listing = database().prepare(
    `SELECT profile_id, name, revision, json_extract(config_json, '$.environment') AS environment,
       profile_id=(SELECT value FROM local_settings WHERE key='current_profile') AS selected
       FROM profiles WHERE deleted_at IS NULL ORDER BY name`,
  );
  for (const item of listing.iterate()) {
    budget();
    const { selected, ...summary } = object(item);
    if (selected === 1) current = str(summary.name);
    bytes += Buffer.byteLength(canonical(summary));
    if (bytes > 8 * 1024 * 1024 || profiles.length >= 10000)
      throw new CliError("internal", "output_limit", "Profile list exceeds its evidence budget; query individual profiles by name.");
    profiles.push(summary);
  }
  return { profiles, current_profile: current };
}
function invalidateAuthentication(p: Obj): void {
  const time = now();
  const id = str(p.profile_id);
  run(
    "UPDATE credential_metadata SET status='cleanup_pending',updated_at=? WHERE profile_id=? AND status IN ('active','staged')",
    time,
    id,
  );
  run(
    "UPDATE profiles SET auth_generation=auth_generation+1,active_credential_ref=NULL,updated_at=? WHERE profile_id=?",
    time,
    id,
  );
  run(
    "UPDATE auth_flows SET state='cancelled',terminal_at=? WHERE profile_id=? AND state IN ('pending','submitting')",
    time,
    id,
  );
}
function expireFlows(): void {
  const time = now();
  run("UPDATE auth_flows SET state='expired',terminal_at=expires_at,reason_json=? WHERE state IN ('pending','submitting') AND expires_at<=?",
    canonical({ subtype: "auth_flow_expired" }), time);
  run("UPDATE auth_flows SET state='failed',terminal_at=strftime('%Y-%m-%dT%H:%M:%fZ',heartbeat_at,'+10 seconds'),reason_json=? WHERE state IN ('pending','submitting') AND heartbeat_at<?",
    canonical({ subtype: "helper_unavailable" }), new Date(Date.now() - 10000).toISOString());
  run("UPDATE credential_metadata SET status='cleanup_pending',updated_at=? WHERE status='staged' AND flow_id IN (SELECT flow_id FROM auth_flows WHERE state IN ('expired','failed','cancelled'))", time);
  // Once terminal history and all credential metadata have gone, the flow
  // cannot stage another write or be selected by a future cleanup.
  const expired = database().prepare(
    `DELETE FROM auth_flows WHERE flow_id IN (
       SELECT flow_id FROM auth_flows WHERE terminal_at<?
       AND NOT EXISTS (SELECT 1 FROM credential_metadata WHERE flow_id=auth_flows.flow_id)
       LIMIT 128
     ) RETURNING flow_id`,
  ).all(new Date(Date.now() - 86400000).toISOString());
  if (directory && expired.length) {
    directory.assertCurrent();
    for (const { flow_id } of expired) {
      if (typeof flow_id !== "string" || !/^[0-9a-f-]{36}$/.test(flow_id)) continue;
      try { unlinkSync(directory.path + "/auth-flow-" + flow_id + ".lock"); }
      catch { /* A helper may never have started. Lock cleanup is best effort. */ }
    }
  }
}
function visibleFlow(args: Obj): Obj | undefined {
  return row(
    `SELECT * FROM auth_flows WHERE flow_id=?
     AND (profile_label=? OR profile_id IN (SELECT profile_id FROM profiles WHERE name=? AND deleted_at IS NULL))
     AND (terminal_at IS NULL OR terminal_at>=?)`,
    str(args.flow_id), str(args.name), str(args.name), new Date(Date.now() - 86400000).toISOString(),
  );
}
function publicFlow(args: Obj): Obj | null {
  const flow = visibleFlow(args);
  if (!flow) return null;
  return { flow_id: flow.flow_id ?? null, flow_state: flow.state === "submitting" ? "pending" : flow.state ?? null,
    phase: flow.state ?? null, reason: flow.reason_json === null ? null : decode(flow.reason_json),
    expires_at: flow.expires_at ?? null, terminal_at: flow.terminal_at ?? null };
}
function op(name: string, args: Obj): Obj {
  if (name === "close") {
    db?.close();
    db = undefined;
    if (databaseFd !== undefined) closeSync(databaseFd);
    directory?.close();
    return {};
  }
  try {
    openStore(name === "info");
  } catch (error) {
    startupFailure = storeError(error);
    throw startupFailure;
  }
  switch (name) {
    case "info":
      return { state_store_id: row("SELECT state_store_id FROM store_meta WHERE singleton=1")?.state_store_id ?? null };
    case "profile.list":
      return waitForLock(profileList);
    case "configForUpdate":
      return { profile: storedProfile(profile(str(args.name))) };
    case "profile.get":
      return { profile: publicProfile(profile(str(args.name))) };
    case "profile.create":
      return tx(() => {
        const config = object(args.config),
          time = now(),
          id = randomUUID();
        if (
          row(
            "SELECT profile_id FROM profiles WHERE name=? AND deleted_at IS NULL",
            str(config.name),
          )
        )
          throw new CliError(
            "conflict",
            "profile_exists",
            "A live profile already uses this name.",
          );
        run(
          "INSERT INTO profiles(profile_id,name,revision,config_json,target_digest,trust_digest,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?)",
          id,
          str(config.name),
          nextProfileRevision(),
          canonical(config),
          str(args.target_digest),
          str(args.trust_digest),
          time,
          time,
        );
        return {
          profile: publicProfile(profile(str(config.name))),
          trust: config.trust ?? {},
        };
      });
    case "profile.update":
      return tx(() => {
        const p = profile(str(args.name));
        if (p.profile_id !== args.profile_id || p.revision !== args.expected_revision)
          throw new CliError(
            "conflict",
            "state_changed",
            "Profile revision changed.",
          );
        const config = object(args.config);
        if (config.name !== p.name && row("SELECT 1 FROM profiles WHERE name=? AND deleted_at IS NULL", str(config.name)))
          throw new CliError("conflict", "profile_exists", "A live profile already uses this name.");
        const authInvalidated = p.target_digest !== args.target_digest || p.trust_digest !== args.trust_digest;
        if (authInvalidated) invalidateAuthentication(p);
        run(
          "UPDATE profiles SET name=?,revision=?,config_json=?,target_digest=?,trust_digest=?,updated_at=? WHERE profile_id=?",
          str(config.name),
          nextProfileRevision(),
          canonical(config),
          str(args.target_digest),
          str(args.trust_digest),
          now(),
          str(p.profile_id),
        );
        return {
          profile: publicProfile(profile(str(config.name))),
          auth_invalidated: authInvalidated,
        };
      });
    case "profile.use":
      return tx(() => {
        const p = profile(str(args.name));
        run(
          "INSERT INTO local_settings VALUES('current_profile',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
          str(p.profile_id),
        );
        return { current_profile: p.name ?? null };
      });
    case "profile.delete":
      return tx(() => {
        const p = profile(str(args.name));
        if (p.revision !== args.expected_revision)
          throw new CliError(
            "conflict",
            "state_changed",
            "Profile revision changed.",
          );
        invalidateAuthentication(p);
        run(
          "UPDATE profiles SET deleted_at=? WHERE profile_id=?",
          now(),
          str(p.profile_id),
        );
        run(
          "DELETE FROM local_settings WHERE key='current_profile' AND value=?",
          str(p.profile_id),
        );
        return {
          deleted_profile_id: p.profile_id ?? null,
        };
      });
    case "auth.logout":
      return tx(() => {
        const p = profile(str(args.name));
        invalidateAuthentication(p);
        return {
          authenticated: false,
          auth_generation: Number(p.auth_generation) + 1,
          credential_cleanup: "pending",
        };
      });
    case "auth.status": {
      const p = profile(str(args.name));
      return {
        authenticated: p.active_credential_ref !== null,
        generation: p.auth_generation ?? null,
        storage:
          object(decode(p.config_json).policy).storage_policy ??
          "keyring_required",
        verification: "not_evaluated",
        expiry_hint: null,
      };
    }
    case "auth.binding": {
      const p = row(
        `SELECT p.*, c.provider FROM profiles p LEFT JOIN credential_metadata c
           ON c.credential_ref=p.active_credential_ref AND c.profile_id=p.profile_id
           AND c.auth_generation=p.auth_generation AND c.status='active'
         WHERE ${args.profile_id ? "p.profile_id" : "p.name"}=? AND p.deleted_at IS NULL`,
        str(args.profile_id ?? args.name));
      if (!p) throw new CliError("config", "profile_not_found", "Profile does not exist.");
      if (p.active_credential_ref !== null && p.provider === null)
        throw new CliError("policy", "store_unsafe", "Active credential binding is inconsistent.");
      const credential = p.active_credential_ref === null ? null : {
        credential_ref: p.active_credential_ref ?? null, provider: p.provider ?? null, auth_generation: p.auth_generation ?? null,
      };
      return { profile: { ...storedProfile(p), auth_generation: p.auth_generation ?? null }, credential,
        target_digest: p.target_digest ?? null, trust_digest: p.trust_digest ?? null,
        state_store_id: row("SELECT state_store_id FROM store_meta")?.state_store_id ?? null };
    }
    case "credential.cleanup.list":
      return tx(() => {
        if (args.reap_flows === true) expireFlows();
        const credentials = database().prepare(
          `SELECT credential_ref,provider,flow_id FROM credential_metadata c
           WHERE status IN ('retired','cleanup_pending')
           AND NOT EXISTS (SELECT 1 FROM profiles p WHERE p.active_credential_ref=c.credential_ref)
           ORDER BY c.updated_at, c.credential_ref LIMIT 128`,
        ).all().map(r => object(r));
        return { credentials,
          state_store_id: row("SELECT state_store_id FROM store_meta")?.state_store_id ?? null };
      });
    case "credential.invalidate":
      return tx(() => {
        // A rejected read concerns only its original binding. A newer login
        // may already be in progress, even if the profile has been renamed.
        const id = str(args.profile_id), ref = str(args.credential_ref);
        if (!row("SELECT 1 FROM profiles WHERE profile_id=? AND active_credential_ref=? AND deleted_at IS NULL", id, ref))
          return { changed: false };
        run("UPDATE profiles SET active_credential_ref=NULL,updated_at=? WHERE profile_id=?", now(), id);
        run("UPDATE credential_metadata SET status='cleanup_pending',updated_at=? WHERE credential_ref=?", now(), ref);
        return { changed: true };
      });
    case "credential.cleanup.attempt":
      return tx(() => {
        run("UPDATE credential_metadata SET updated_at=? WHERE credential_ref=? AND status IN ('retired','cleanup_pending')",
          now(), str(args.credential_ref));
        return {};
      });
    case "credential.cleanup.done":
      return tx(() => {
        run("DELETE FROM credential_metadata WHERE credential_ref=? AND status IN ('retired','cleanup_pending') AND NOT EXISTS (SELECT 1 FROM profiles WHERE active_credential_ref=credential_metadata.credential_ref)", str(args.credential_ref));
        return {};
      });
    case "flow.create":
      return tx(() => {
        expireFlows();
        const p = profile(str(args.name));
        if (args.expected_revision !== undefined && args.expected_revision !== p.revision)
          throw new CliError("conflict", "state_changed", "Profile changed before login started.");
        const existing = row(
          "SELECT * FROM auth_flows WHERE profile_id=? AND state IN ('pending','submitting')",
          str(p.profile_id),
        );
        if (existing) return { flow: existing, created: false };
        const id = randomUUID(),
          time = now();
        run(
          "INSERT INTO auth_flows(flow_id,profile_id,profile_label,auth_generation,target_digest,trust_digest,helper_instance_id,state,created_at,expires_at,heartbeat_at) VALUES(?,?,?,?,?,?,?,'pending',?,?,?)",
          id,
          str(p.profile_id),
          str(p.name),
          Number(p.auth_generation),
          str(p.target_digest),
          str(p.trust_digest),
          randomUUID(),
          time,
          new Date(Date.now() + 300000).toISOString(),
          time,
        );
        return {
          flow: row("SELECT * FROM auth_flows WHERE flow_id=?", id) ?? {},
          created: true,
        };
      });
    case "flow.submit":
      return tx(() => {
        expireFlows();
        const f = row(
          "SELECT * FROM auth_flows WHERE flow_id=?",
          str(args.flow_id),
        );
        if (!f || f.state !== "pending" || str(f.expires_at) <= now())
          throw new CliError(
            "conflict",
            "state_changed",
            "Flow cannot accept another submission.",
          );
        run(
          "UPDATE auth_flows SET state='submitting' WHERE flow_id=?",
          str(f.flow_id),
        );
        return {};
      });
    case "flow.stage":
      return tx(() => {
        expireFlows();
        const f = row(
          "SELECT * FROM auth_flows WHERE flow_id=?",
          str(args.flow_id),
        );
        if (!f || f.state !== "submitting")
          throw new CliError(
            "conflict",
            "state_changed",
            "Flow is not submitting.",
          );
        const reference = randomUUID();
        run(
          "INSERT INTO credential_metadata(credential_ref,flow_id,profile_id,auth_generation,provider,status,created_at,updated_at) VALUES(?,?,?,?,?,'staged',?,?)",
          reference,
          str(f.flow_id),
          str(f.profile_id),
          Number(f.auth_generation),
          str(args.provider),
          now(),
          now(),
        );
        return { credential_ref: reference };
      });
    case "flow.activate":
      return tx(() => {
        expireFlows();
        const f = row(
          "SELECT * FROM auth_flows WHERE flow_id=?",
          str(args.flow_id),
        );
        const p = f
          ? row(
              "SELECT * FROM profiles WHERE profile_id=? AND deleted_at IS NULL",
              str(f.profile_id),
            )
          : undefined;
        const c = row(
          "SELECT * FROM credential_metadata WHERE credential_ref=? AND status='staged'",
          str(args.credential_ref),
        );
        if (
          !f ||
          !p ||
          !c ||
          f.state !== "submitting" ||
          str(f.expires_at) <= now() ||
          f.auth_generation !== p.auth_generation ||
          f.target_digest !== p.target_digest ||
          f.trust_digest !== p.trust_digest ||
          c.profile_id !== p.profile_id ||
          c.auth_generation !== p.auth_generation ||
          c.flow_id !== f.flow_id
        )
          throw new CliError(
            "conflict",
            "state_changed",
            "Flow was cancelled, expired, or fenced.",
          );
        run(
          "UPDATE credential_metadata SET status='retired',updated_at=? WHERE profile_id=? AND status='active'",
          now(),
          str(p.profile_id),
        );
        run(
          "UPDATE credential_metadata SET status='active',updated_at=? WHERE credential_ref=?",
          now(),
          str(c.credential_ref),
        );
        run(
          "UPDATE profiles SET active_credential_ref=? WHERE profile_id=?",
          str(c.credential_ref),
          str(p.profile_id),
        );
        run(
          "UPDATE auth_flows SET state='authenticated',terminal_at=? WHERE flow_id=?",
          now(),
          str(f.flow_id),
        );
        return { authenticated: true };
      });
    case "flow.status": {
      const result = tx(() => { expireFlows(); return publicFlow(args); });
      if (result === null)
        throw new CliError("not_found", "auth_flow_not_found", "Authentication flow does not exist or its retention period has ended.");
      return result;
    }
    case "flow.helper":
      return tx(() => {
        expireFlows();
        const flow = row("SELECT * FROM auth_flows WHERE flow_id=? AND helper_instance_id=? AND state IN ('pending','submitting')",
          str(args.flow_id), str(args.helper_instance_id));
        const p = flow ? row("SELECT * FROM profiles WHERE profile_id=? AND deleted_at IS NULL", str(flow.profile_id)) : undefined;
        if (!flow || !p || flow.auth_generation !== p.auth_generation || flow.target_digest !== p.target_digest || flow.trust_digest !== p.trust_digest)
          throw new CliError("authentication", "auth_flow_unavailable", "Login flow is no longer active for this target.");
        return { profile: { ...storedProfile(p), auth_generation: p.auth_generation ?? null }, flow, state_store_id: row("SELECT state_store_id FROM store_meta")?.state_store_id ?? null };
      });
    case "flow.heartbeat":
      return tx(() => {
        expireFlows();
        const flow = row("SELECT * FROM auth_flows WHERE flow_id=? AND helper_instance_id=?",
          str(args.flow_id), str(args.helper_instance_id));
        if (!flow) throw new CliError("not_found", "auth_flow_not_found", "Authentication helper binding does not exist.");
        const active = ["pending", "submitting"].includes(str(flow.state));
        if (active) run("UPDATE auth_flows SET heartbeat_at=? WHERE flow_id=?", now(), str(flow.flow_id));
        return { active, flow_state: flow.state ?? null };
      });
    case "flow.fail":
      return tx(() => {
        const reasons = ["helper_unavailable", "login_rejected", "login_transport_failed", "credential_store_unavailable", "invalid_credential", "ca_changed", "unsafe_ca_file"];
        const reason = str(args.reason);
        if (!reasons.includes(reason)) throw new CliError("internal", "contract_violation", "Invalid flow failure reason.");
        expireFlows();
        run("UPDATE auth_flows SET state='failed',terminal_at=?,reason_json=? WHERE flow_id=? AND helper_instance_id=? AND state IN ('pending','submitting')",
          now(), canonical({ subtype: reason }), str(args.flow_id), str(args.helper_instance_id));
        run("UPDATE credential_metadata SET status='cleanup_pending',updated_at=? WHERE status='staged' AND flow_id IN (SELECT flow_id FROM auth_flows WHERE flow_id=? AND helper_instance_id=? AND state='failed')",
          now(), str(args.flow_id), str(args.helper_instance_id));
        return {};
      });
    case "flow.cancel": {
      const result = tx(() => {
        expireFlows();
        const f = visibleFlow(args);
        if (!f) return null;
        const changed = ["pending", "submitting"].includes(str(f.state));
        if (changed) {
          run(
            "UPDATE auth_flows SET state='cancelled',terminal_at=? WHERE flow_id=?",
            now(),
            str(f.flow_id),
          );
          run(
            "UPDATE credential_metadata SET status='cleanup_pending',updated_at=? WHERE flow_id=? AND status='staged'",
            now(),
            str(f.flow_id),
          );
        }
        return {
          flow_id: f.flow_id ?? null,
          flow_state: changed ? "cancelled" : (f.state ?? null),
          changed,
        };
      });
      if (result === null)
        throw new CliError("not_found", "auth_flow_not_found", "Authentication flow does not exist or its retention period has ended.");
      return result;
    }
    default:
      throw new CliError(
        "internal",
        "contract_violation",
        "Unknown private StateStore operation.",
      );
  }
}
port.on("message", (message: unknown) => {
  let id: Json = null;
  try {
    const m = object(message);
    id = m.id ?? null;
    operationDeadline = typeof m.deadline === "number" ? m.deadline : 0;
    if (m.op !== "close") budget();
    const value = op(str(m.op), object(m.args));
    port.postMessage({ id, value });
  } catch (error) {
    const failure = storeError(error);
    port.postMessage({
      id,
      error: {
        type: failure.type,
        subtype: failure.subtype,
        message: failure.message,
      },
    });
  }
});
