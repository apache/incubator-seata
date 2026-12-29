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
import { CliError } from "../../protocol/error.js";
import { type Obj, str } from "../../protocol/value.js";

export function profileProxy(management: Obj): string | undefined {
  if (management.proxy_mode === "direct" && management.proxy_endpoint === undefined) return undefined;
  if (management.proxy_mode === "explicit") {
    const proxy = proxyUrl(str(management.proxy_endpoint));
    for (const name of ["console_endpoint", "naming_endpoint"])
      if (typeof management[name] === "string") validateProxyRoute(proxy, new URL(management[name]));
    return proxy.href.replace(/\/$/, "");
  }
  throw new CliError("policy", "transport_policy_unsupported", "Use direct transport or an explicitly trusted HTTP(S) proxy.");
}
export function validateProxyRoute(proxy: URL, target: URL): void {
  if (target.protocol === "http:" && proxy.protocol === "http:" && !["localhost", "127.0.0.1", "[::1]"].includes(proxy.hostname))
    throw new CliError("policy", "trust_required", "Plain HTTP management traffic cannot be sent through a non-loopback plaintext proxy; use HTTPS.");
}

export function proxyUrl(raw: string): URL {
  try {
    const url = new URL(raw);
    if (!raw || /[\x00-\x20\x7f\\?#%]/.test(raw) || /(?:^|\/)\.{1,2}(?:\/|$)/.test(raw) || !["http:", "https:"].includes(url.protocol) ||
        url.username || url.password || url.pathname !== "/" || url.search || url.hash) throw new Error();
    return url;
  } catch { throw new CliError("validation", "invalid_proxy_endpoint", "Proxy endpoint must be an HTTP(S) origin without credentials, path, query or fragment."); }
}
