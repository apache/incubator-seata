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

export function outputs(registry) {
  const text = { type: "string" };
  const bool = { type: "boolean" };
  const generation = { type: "integer", minimum: 0 };
  const cleanup = { enum: ["complete", "pending"] };
  const assurance = { enum: ["local_user_file", "os_keyring"] };
  const flowState = { enum: ["pending", "authenticated", "failed", "expired", "cancelled"] };
  const dateTime = { type: "string", format: "date-time" };
  const strings = { type: "array", items: text };
  const obj = (properties) => ({
    type: "object",
    properties,
    required: Object.keys(properties),
    additionalProperties: true,
  });
  const nullableText = { type: ["string", "null"] };
  const array = (items) => ({ type: "array", items });
  const record = { type: "object" };
  const profileInput = registry.find((s) => s.id === "profile.create")
    .invocation.properties.input.properties.config;
  const management = profileInput.properties.management;
  const { ca_ref, ...publicManagement } = management.properties;
  const identity = {
    name: profileInput.properties.name,
    environment: profileInput.properties.environment,
    profile_id: text,
    revision: { type: "integer", minimum: 1 },
  };
  const profile = {
    ...profileInput,
    properties: {
      ...profileInput.properties,
      ...identity,
      management: { ...management, properties: publicManagement },
      trust: obj({
        state: { enum: ["accepted", "unverified"] },
        accepted_target_digest: nullableText,
      }),
    },
    required: [
      ...profileInput.required,
      "profile_id",
      "revision",
      "trust",
    ],
  };
  const status = { enum: ["available", "unavailable", "degraded", "not_evaluated"] };
  return {
    "system.version": obj({
      versions: obj({
        cli: text,
        protocol: { const: "0.1" },
        node: text,
        implementation: { const: "typescript" },
      }),
      contract_revision: { const: "R9" },
      state_store_id: nullableText,
    }),
    "system.help": obj({
      help_text: text,
      resolved_path: strings,
      format: { const: "text" },
    }),
    "system.schema": obj({
      command_id: text,
      schema_version: text,
      invocation_schema: record,
      output_schema: record,
      output_schema_status: { enum: ["implemented", "not_implemented"] },
    }),
    "system.capabilities": obj({
      commands: array(
        obj({
          command_id: text,
          risk: text,
          confirmation: text,
          schema_version: text,
          backends: text,
          status,
          reason_code: text,
          observed_at: { type: "string", format: "date-time" },
          scope: { enum: ["local", "profile"] },
          source: text,
        }),
      ),
      runtime: obj({
        authenticated: text,
        management_reachable: text,
        storage_safe: status,
        compatibility_evidence: text,
        server_mutations: { const: "disabled" },
        release_scope: { const: "read_only" },
        production_writes: { const: false },
        optional_sources: obj(
          Object.fromEntries(
            ["logs", "metrics", "database", "config_center"].map((k) => [
              k,
              { const: "not_implemented" },
            ]),
          ),
        ),
      }),
      assurance: obj({
        server_cas: { const: false },
        server_idempotency: { const: false },
        dedup_scope: { const: "not_available" },
        causality: { const: "unproven" },
      }),
    }),
    "profile.list": obj({
      profiles: array({ ...obj(identity), additionalProperties: false }),
      current_profile: nullableText,
    }),
    "profile.get": obj({ profile }),
    "profile.create": obj({ profile, trust: profile.properties.trust }),
    "profile.update": obj({
      profile,
      auth_invalidated: bool,
      credential_cleanup: cleanup,
    }),
    "profile.use": obj({ current_profile: text }),
    "profile.delete": obj({
      deleted_profile_id: text,
      credential_cleanup: cleanup,
    }),
    "auth.status": {
      ...obj({
        authenticated: bool, generation, storage: { enum: ["protected_file", "keyring_required"] },
        verification: { enum: ["not_evaluated", "not_authenticated", "credential_changed", "invalid", "unavailable"] },
        expiry_hint: nullableText, assurance,
        verification_scope: { const: "naming_namespace_read" },
        probe_result: { const: "read_succeeded" }, reason_code: text, observed_at: dateTime,
        credential_cleanup: cleanup,
      }),
      required: ["authenticated", "generation", "storage", "verification", "expiry_hint", "assurance"],
      additionalProperties: false,
    },
    "auth.logout": obj({ authenticated: { const: false }, auth_generation: generation, credential_cleanup: cleanup }),
    "auth.login.cancel": obj({ flow_id: text, flow_state: flowState, changed: bool }),
    "auth.login.status": obj({
      flow_id: text, flow_state: flowState, phase: { enum: [...flowState.enum, "submitting"] },
      reason: { type: ["object", "null"] }, expires_at: dateTime, terminal_at: nullableText,
    }),
    "auth.login": {
      ...obj({
        flow_id: text, flow_state: { const: "pending" }, expires_at: dateTime, assurance,
        host_support: { const: "not_evaluated" }, verification_url: { type: "string", format: "uri" },
        verification_url_available: { const: false },
      }),
      required: ["flow_id", "flow_state", "expires_at", "assurance", "host_support"],
      oneOf: ["verification_url", "verification_url_available"].map(key => ({
        type: "object", properties: { [key]: {} }, required: [key],
      })),
      additionalProperties: false,
    },
  };
}
