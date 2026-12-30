-- Licensed to the Apache Software Foundation (ASF) under one or more
-- contributor license agreements.  See the NOTICE file distributed with
-- this work for additional information regarding copyright ownership.
-- The ASF licenses this file to You under the Apache License, Version 2.0
-- (the "License"); you may not use this file except in compliance with
-- the License.  You may obtain a copy of the License at
--
-- http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.
CREATE TABLE store_meta (
  singleton INTEGER PRIMARY KEY CHECK (singleton = 1),
  state_store_id TEXT NOT NULL UNIQUE,
  schema_version INTEGER NOT NULL CHECK (schema_version = 1),
  profile_revision INTEGER NOT NULL DEFAULT 0 CHECK (profile_revision BETWEEN 0 AND 2147483647),
  created_at TEXT NOT NULL
);

CREATE TABLE profiles (
  profile_id TEXT PRIMARY KEY,
  name TEXT NOT NULL CHECK (length(name) BETWEEN 1 AND 128),
  revision INTEGER NOT NULL CHECK (revision > 0),
  auth_generation INTEGER NOT NULL DEFAULT 0 CHECK (auth_generation >= 0),
  config_json TEXT NOT NULL CHECK (json_valid(config_json)),
  target_digest TEXT NOT NULL,
  trust_digest TEXT NOT NULL,
  active_credential_ref TEXT,
  deleted_at TEXT,
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL,
  FOREIGN KEY (active_credential_ref) REFERENCES credential_metadata(credential_ref)
    DEFERRABLE INITIALLY DEFERRED
);
CREATE UNIQUE INDEX profiles_live_name ON profiles(name) WHERE deleted_at IS NULL;

-- Secret lives in a provider. This is ownership/cleanup metadata, not a secret copy.
CREATE TABLE credential_metadata (
  credential_ref TEXT PRIMARY KEY,
  flow_id TEXT NOT NULL UNIQUE REFERENCES auth_flows(flow_id),
  profile_id TEXT NOT NULL REFERENCES profiles(profile_id),
  auth_generation INTEGER NOT NULL CHECK (auth_generation >= 0),
  provider TEXT NOT NULL CHECK (provider IN ('keyring','protected_file')),
  status TEXT NOT NULL CHECK (status IN ('staged','active','retired','cleanup_pending')),
  created_at TEXT NOT NULL,
  updated_at TEXT NOT NULL
);

CREATE TABLE auth_flows (
  flow_id TEXT PRIMARY KEY,
  profile_id TEXT NOT NULL REFERENCES profiles(profile_id),
  profile_label TEXT NOT NULL,
  auth_generation INTEGER NOT NULL CHECK (auth_generation >= 0),
  target_digest TEXT NOT NULL,
  trust_digest TEXT NOT NULL,
  helper_instance_id TEXT NOT NULL UNIQUE,
  state TEXT NOT NULL CHECK (state IN ('pending','submitting','authenticated','failed','expired','cancelled')),
  reason_json TEXT CHECK (reason_json IS NULL OR json_valid(reason_json)),
  created_at TEXT NOT NULL,
  expires_at TEXT NOT NULL,
  heartbeat_at TEXT NOT NULL,
  terminal_at TEXT,
  CHECK ((state IN ('pending','submitting') AND terminal_at IS NULL)
      OR (state IN ('authenticated','failed','expired','cancelled') AND terminal_at IS NOT NULL))
);
CREATE UNIQUE INDEX auth_one_active_flow ON auth_flows(profile_id)
  WHERE state IN ('pending','submitting');

CREATE TRIGGER monotonic_auth_flow BEFORE UPDATE OF state ON auth_flows
WHEN NOT (
  OLD.state=NEW.state
  OR (OLD.state='pending' AND NEW.state IN ('submitting','failed','expired','cancelled'))
  OR (OLD.state='submitting' AND NEW.state IN ('authenticated','failed','expired','cancelled'))
)
BEGIN SELECT RAISE(ABORT,'auth flow cannot be reopened'); END;

CREATE TABLE local_settings (key TEXT PRIMARY KEY, value TEXT NOT NULL);
