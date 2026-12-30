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
import { type Obj, object, str, digest } from "../protocol/value.js";
import { CliError } from "../protocol/error.js";
import { cleanupCredentials } from "../adapter/auth/cleanup.js";
import { StateStore } from "../adapter/statestore/client.js";
import { type Invocation, validate } from "../command/registry.js";
import { profileProxy, proxyUrl } from "../adapter/transport/proxy.js";

export function endpoint(
  raw: string,
  environment: string,
  accepted: boolean,
  normalize = true,
): string {
  if (
    /[\u0000-\u0020\\?#]/.test(raw) ||
    /%(?:2f|5c|2e|00|25)/i.test(raw) ||
    /(?:^|\/)\.{1,2}(?:\/|$)/.test(raw)
  )
    throw new CliError(
      "validation",
      "invalid_argument",
      "Endpoint contains ambiguous path, query, fragment, or whitespace.",
    );
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new CliError(
      "validation",
      "invalid_argument",
      "Invalid endpoint URL.",
    );
  }
  if (
    !["http:", "https:"].includes(url.protocol) ||
    url.username ||
    url.password ||
    url.search ||
    url.hash
  )
    throw new CliError(
      "validation",
      "invalid_argument",
      "Endpoint must be HTTP(S) without credentials, query or fragment.",
    );
  if (
    url.protocol === "http:" &&
    (environment !== "development" ||
      !["127.0.0.1", "[::1]", "localhost"].includes(url.hostname) ||
      !accepted)
  )
    throw new CliError(
      "policy",
      "trust_required",
      "HTTP is allowed only for an explicitly accepted development loopback endpoint.",
    );
  // Only the slash added by URL for a bare origin is redundant. A trailing
  // slash in a non-root path may be significant to the management server.
  if (!normalize) return raw;
  return url.pathname === "/" ? url.origin : url.href;
}
export function profileConfig(
  input: Obj,
  accepted: boolean,
  normalizeManagement = true,
): { config: Obj; target_digest: string; trust_digest: string } {
  const environment = str(input.environment),
    m = object(input.management),
    target = object(input.target);
  const management: Obj = {
    ...m,
    console_endpoint: endpoint(str(m.console_endpoint), environment, accepted, normalizeManagement),
    proxy_mode: m.proxy_mode ?? "direct",
    ca_ref: m.ca_ref ?? "system",
  };
  if (m.naming_endpoint !== undefined)
    management.naming_endpoint = endpoint(
      str(m.naming_endpoint),
      environment,
      accepted,
      normalizeManagement,
    );
  if (management.proxy_mode === "explicit" && !m.proxy_endpoint)
    throw new CliError(
      "validation",
      "invalid_argument",
      "Explicit proxy mode requires proxy_endpoint.",
    );
  if (management.proxy_mode !== "explicit" && m.proxy_endpoint)
    throw new CliError(
      "validation",
      "invalid_argument",
      "proxy_endpoint requires explicit proxy mode.",
    );
  if (normalizeManagement && m.proxy_endpoint)
    // A CONNECT proxy is a separately accepted hop, not the management origin.
    // HTTPS remains mandatory for production Console/Naming endpoints above.
    management.proxy_endpoint = proxyUrl(str(m.proxy_endpoint)).href.replace(/\/$/, "");
  profileProxy(management);
  const usesHttp = [management.console_endpoint, management.naming_endpoint]
    .some(value => typeof value === "string" && new URL(value).protocol === "http:");
  const policy: Obj = {
    require_https: !usesHttp,
    allow_selector_only_high_risk: false,
    storage_policy: "keyring_required",
    ...(input.policy ? object(input.policy) : {}),
  };
  if (usesHttp && policy.require_https === true)
    throw new CliError("policy", "trust_required", "Profile policy requires HTTPS management endpoints.");
  if (environment === "production" && policy.require_https === false)
    throw new CliError(
      "policy",
      "trust_required",
      "Production profiles require HTTPS.",
    );
  return profileRecord(str(input.name), { management, target, environment, policy }, accepted);
}

function profileRecord(name: string, settings: Obj, accepted: boolean, previousTrust?: Obj) {
  const target_digest = digest(settings);
  const trust = accepted
    ? { state: "accepted", accepted_target_digest: target_digest }
    : previousTrust ?? { state: "unverified", accepted_target_digest: null };
  return {
    config: { name, ...settings, trust },
    target_digest,
    trust_digest: digest(trust),
  };
}
function checkedRecord(inv: Invocation, record: ReturnType<typeof profileConfig>) {
  const { trust, ...config } = record.config;
  validate({ ...inv, command: "profile.create", input: { config } });
  return record;
}
export async function localCommand(
  inv: Invocation,
  signal: AbortSignal,
): Promise<Obj> {
  const store = new StateStore(undefined, Number(inv.options.timeout_ms));
  let failed = false;
  try {
    switch (inv.command) {
      case "profile.create": {
        const config = profileConfig(object(inv.input.config), inv.input.accept_target === true);
        return await store.call("profile.create", checkedRecord(inv, config), signal);
      }
      case "profile.update": {
        const old = object(
          (
            await store.call(
              "configForUpdate",
              { name: inv.input.name ?? null },
              signal,
            )
          ).profile,
        );
        if (old.revision !== inv.input.expected_revision)
          throw new CliError("conflict", "state_changed", "Profile revision changed.");
        const settings = object({
          environment: old.environment,
          management: old.management,
          target: old.target,
          policy: old.policy,
        });
        const patch = object(inv.input.patch);
        const accepted = inv.input.accept_target === true;
        const renameOnly = typeof patch.name === "string" && Object.keys(patch).length === 1;
        const updated: Obj = { ...settings, name: str(old.name), ...patch };
        if (patch.management !== undefined) {
          // Public profiles omit ca_ref. Only an explicit value (including
          // "system") can replace the private reference on a round trip.
          updated.management = {
            ca_ref: object(old.management).ca_ref ?? "system",
            ...object(patch.management),
          };
        }
        if (patch.policy !== undefined) {
          updated.policy = { ...object(old.policy), ...object(patch.policy) };
        }
        const config = renameOnly
          ? profileRecord(str(patch.name), settings, accepted, object(old.trust))
          : profileConfig(updated, accepted, patch.management !== undefined);
        const result = await store.call(
          "profile.update",
          {
            ...checkedRecord(inv, config),
            name: inv.input.name ?? null,
            profile_id: old.profile_id ?? null,
            expected_revision: inv.input.expected_revision ?? null,
          },
          signal,
        );
        return { ...result, credential_cleanup: result.auth_invalidated ? await cleanupCredentials(store, signal) : "complete" };
      }
      case "profile.delete": {
        const result = await store.call(inv.command, inv.input, signal);
        return { ...result, credential_cleanup: await cleanupCredentials(store, signal) };
      }
      default:
        return await store.call(inv.command, inv.input, signal);
    }
  } catch (error) {
    failed = true;
    throw error;
  } finally {
    try {
      await store.close();
    } catch (error) {
      // Do not replace the operation's cancellation or timeout with cleanup.
      if (!failed) throw error;
    }
  }
}
