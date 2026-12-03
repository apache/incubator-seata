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
import { closeSync, fstatSync, statSync } from "node:fs";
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
  const result = database()
    .prepare(sql)
    .get(...args);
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
  database().exec("BEGIN IMMEDIATE");
  try {
    const result = body();
    database().exec("COMMIT");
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
function budget(): number {
  const remaining = Math.floor(operationDeadline - performance.now());
  if (remaining <= 0)
    throw new CliError(
      "cancelled",
      "context_cancelled",
      "StateStore operation deadline expired; inspect durable state.",
    );
  if (db) db.exec("PRAGMA busy_timeout=" + Math.min(5000, remaining));
  return Math.min(5000, remaining);
}
function schemaFingerprint(): string {
  return digest(
    database()
      .prepare(
        "SELECT type,name,tbl_name,sql FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' ORDER BY type,name",
      )
      .all()
      .map(object),
  );
}
function openStore(existing: boolean): void {
  if (startupFailure) throw startupFailure;
  if (db) return;
  directory = new PrivateDirectory(str(object(workerData).directory), !existing);
  databaseFd = directory.file("state.db", !existing);
  directory.checkAuxiliary();
  db = new DatabaseSync(directory.path + "/state.db", {
    enableForeignKeyConstraints: true,
    enableDoubleQuotedStringLiterals: false,
    allowExtension: false,
  });
  const before = fstatSync(databaseFd),
    after = statSync(directory.path + "/state.db");
  if (before.ino !== after.ino || before.dev !== after.dev)
    throw new CliError(
      "policy",
      "store_unsafe",
      "Database identity changed while opening.",
    );
  const version = row("PRAGMA user_version")?.user_version;
  if ((version !== 0 || existing) && version !== 1)
    throw new CliError(
      "policy",
      "store_unsafe",
      "Unsupported StateStore schema; no automatic migration.",
    );
  db.exec(
    "PRAGMA busy_timeout=" +
      budget() +
      "; PRAGMA journal_mode=WAL; PRAGMA synchronous=FULL; PRAGMA foreign_keys=ON;",
  );
  if (
    row("PRAGMA journal_mode")?.journal_mode !== "wal" ||
    row("PRAGMA synchronous")?.synchronous !== 2 ||
    row("PRAGMA foreign_keys")?.foreign_keys !== 1
  )
    throw new CliError(
      "policy",
      "store_unsafe",
      "SQLite durability settings were not accepted.",
    );
  if (version === 0) tx(() => {
    if (
      !row(
        "SELECT name FROM sqlite_master WHERE type='table' AND name='store_meta'",
      )
    ) {
      if (
        row(
          "SELECT name FROM sqlite_master WHERE name NOT LIKE 'sqlite_%' LIMIT 1",
        )
      )
        throw new CliError(
          "policy",
          "store_unsafe",
          "Unrecognized existing StateStore.",
        );
      db?.exec(
        resource("api/store/schema.sql").toString("utf8"),
      );
      run(
        "INSERT INTO store_meta(singleton,state_store_id,schema_version,created_at) VALUES(1,?,1,?)",
        randomUUID(),
        now(),
      );
      db?.exec("PRAGMA user_version=1;");
      run(
        "INSERT INTO local_settings VALUES(?,?)",
        "ddl_digest",
        digest(resource("api/store/schema.sql").toString("utf8")),
      );
      run(
        "INSERT INTO local_settings VALUES(?,?)",
        "schema_fingerprint",
        schemaFingerprint(),
      );
    }
  });
  if (
    row("PRAGMA user_version")?.user_version !== 1 ||
    row("SELECT schema_version FROM store_meta WHERE singleton=1")
      ?.schema_version !== 1
  )
    throw new CliError(
      "policy",
      "store_unsafe",
      "Unsupported StateStore schema; no automatic migration.",
    );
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
      ?.value !== schemaFingerprint()
  )
    throw new CliError(
      "policy",
      "store_unsafe",
      "StateStore tables, indexes or triggers changed.",
    );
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
function publicProfile(p: Obj): Obj {
  return {
    ...decode(p.config_json),
    profile_id: p.profile_id ?? null,
    revision: p.revision ?? null,
  };
}
function profileList(): Obj[] {
  const profiles: Obj[] = [];
  let bytes = 0;
  for (const p of database()
    .prepare("SELECT * FROM profiles WHERE deleted_at IS NULL ORDER BY name")
    .iterate()) {
    budget();
    const profile = publicProfile(object(p));
    bytes += Buffer.byteLength(canonical(profile));
    if (bytes > 8 * 1024 * 1024 || profiles.length >= 10000)
      throw new CliError(
        "internal",
        "output_limit",
        "Profile list exceeds its evidence budget; query individual profiles by name.",
      );
    profiles.push(profile);
  }
  return profiles;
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
    startupFailure = safeError(error);
    throw startupFailure;
  }
  switch (name) {
    case "info":
      return { state_store_id: row("SELECT state_store_id FROM store_meta WHERE singleton=1")?.state_store_id ?? null };
    case "profile.list":
      return {
        profiles: profileList(),
        current_profile:
          row(
            "SELECT name FROM profiles WHERE profile_id=(SELECT value FROM local_settings WHERE key='current_profile') AND deleted_at IS NULL",
          )?.name ?? null,
      };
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
          "INSERT INTO profiles(profile_id,name,revision,config_json,target_digest,trust_digest,created_at,updated_at) VALUES(?,?,1,?,?,?,?,?)",
          id,
          str(config.name),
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
          "UPDATE profiles SET name=?,revision=revision+1,config_json=?,target_digest=?,trust_digest=?,updated_at=? WHERE profile_id=?",
          str(config.name),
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
          "UPDATE profiles SET deleted_at=?,revision=revision+1 WHERE profile_id=?",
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
    const failure = safeError(error);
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
