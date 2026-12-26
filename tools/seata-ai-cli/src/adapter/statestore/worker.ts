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
