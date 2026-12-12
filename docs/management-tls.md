<!--
    Licensed to the Apache Software Foundation (ASF) under one or more
    contributor license agreements.  See the NOTICE file distributed with
    this work for additional information regarding copyright ownership.
    The ASF licenses this file to You under the Apache License, Version 2.0
    (the "License"); you may not use this file except in compliance with
    the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

    Unless required by applicable law or agreed to in writing, software
    distributed under the License is distributed on an "AS IS" BASIS,
    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
    See the License for the specific language governing permissions and
    limitations under the License.
-->

# Mutual TLS for TC management

Set `-Dseata.management.tls.enabled=true` on participating TC, NamingServer, and direct Raft discovery client JVMs to use mutually authenticated HTTPS on the existing TC service port. The default is `false`. TC continues to accept its binary RPC and gRPC protocols on that port.

## Configure identities

Each process needs its own private key and certificate chain in a PKCS12 keystore, and a separate PKCS12 truststore containing the CA certificates for its peers. TC server certificates need a subject alternative name matching the advertised IP address or DNS name. Issue certificates for their respective TLS server or client use. Limit the truststore to the relevant deployment. Set the following JVM options on each process:

```text
-Dseata.management.tls.enabled=true
-Dseata.management.tls.keyStore=/etc/seata/tls/identity.p12
-Dseata.management.tls.trustStore=/etc/seata/tls/peers.p12
```

Supply the store passwords using the environment variables `SEATA_MANAGEMENT_KEY_PASSWORD` and `SEATA_MANAGEMENT_TRUST_PASSWORD`. Protect key files and inject passwords through the deployment's secret management. The private key and its store must use the same password.

TC grants a trusted client the cluster discovery, watch and health routes. On **each TC**, set `-Dseata.management.tls.adminFingerprints=<sha256>,<sha256>` to grant the listed client certificates access to other management operations. Supply the SHA-256 fingerprint of each administrator or NamingServer client leaf certificate. The list is empty by default. Use the fingerprint from `openssl x509 -in client.pem -noout -fingerprint -sha256`; colons and letter case are accepted. Keep discovery client certificates out of the administrator list.

## Deploy and verify

Stage the same software and the appropriate key material on TCs, NamingServers and Raft clients first. Coordinate the mode switch, or deploy a separate enabled cluster and switch its callers together. A plaintext-only caller cannot use an enabled TC. Failure to load a configured store prevents the TLS endpoint from starting. Restart processes to change certificates or settings. During rotation, configure overlapping administrator fingerprints before replacing client certificates.

Raft discovery uses HTTPS long polling in this mode. Update HTTP health probes and direct administration clients to present trusted client certificates and verify the server certificate. For example:

```shell
curl --cacert tc-ca.pem --cert probe.pem --key probe.key https://tc.example.org:8091/health
```

NamingServer initiates HTTPS for control requests even when a registration advertises HTTP. Use an administrator certificate for NamingServer and limit the TC certificates its dedicated truststore accepts.

## Authenticate NamingServer registration

To identify callers that may register, batch-register or unregister nodes, set
`-Dseata.management.tls.namingRegistrationEnabled=true` on NamingServer and its naming-registry clients.
This separate switch defaults to `false`. It covers both the `/naming/v1` and `/api/v1/naming` routes.
Configure `seata.management.tls.adminFingerprints` **on NamingServer** with the leaf certificate fingerprints
of the TCs and any delegated registration services that may update registrations.
An empty list in this mode denies all registration changes. A discovery-only caller can use its own certificate.
Keep the existing NamingServer login and token configuration.

Enable native HTTPS on NamingServer with Spring Boot's server configuration, for example:

```yaml
server:
  ssl:
    enabled: true
    key-store: file:/etc/seata/tls/identity.p12
    key-store-type: PKCS12
    key-store-password: ${SEATA_MANAGEMENT_KEY_PASSWORD}
    trust-store: file:/etc/seata/tls/peers.p12
    trust-store-type: PKCS12
    trust-store-password: ${SEATA_MANAGEMENT_TRUST_PASSWORD}
    client-auth: want
```

Set the dedicated JVM keystore, truststore and password variables from the identity section on NamingServer and each participating client. Put the server address in its certificate SAN. The built-in naming-registry client uses HTTPS for login, discovery, watch, registration and removal when this switch is enabled. A delegated registration tool must present a listed certificate and its existing token. Upgrade callers and stage keys before switching the listener and its callers together. For rotation, list both old and new fingerprints during the overlap.
