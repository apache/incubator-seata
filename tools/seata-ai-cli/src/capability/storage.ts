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
import { PrivateDirectory } from "../platform/private-directory.js";
import { StateStore, stateDirectory } from "../adapter/statestore/client.js";
import { lstatSync } from "node:fs";
import { str } from "../protocol/value.js";
import { resolve, join } from "node:path";

export async function inspectStorage(
  signal: AbortSignal,
  timeoutMs: number,
): Promise<{ status: "available" | "unavailable" | "not_evaluated"; id: string | null }> {
  signal.throwIfAborted();
  const configuredPath = stateDirectory();
  if (!configuredPath) return { status: "unavailable", id: null };
  const path = resolve(configuredPath);
  if (!["linux", "darwin"].includes(process.platform) || path === "/") return { status: "unavailable", id: null };
  try {
    if (!lstatSync(path, { throwIfNoEntry: false })) return { status: "not_evaluated", id: null };
    const directory = new PrivateDirectory(path, false);
    try {
      if (!lstatSync(join(directory.path, "state.db"), { throwIfNoEntry: false }))
        return { status: "not_evaluated", id: null };
    } finally {
      directory.close();
    }
    const store = new StateStore(path, timeoutMs);
    try {
      const info = await store.call("info", {}, signal);
      return { status: "available", id: str(info.state_store_id) };
    } finally {
      await store.close();
    }
  } catch {
    signal.throwIfAborted();
    return { status: "unavailable", id: null };
  }
}
