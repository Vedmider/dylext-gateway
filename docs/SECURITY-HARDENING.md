# Hardening a remote deployment (dylext S5.32)

The default (`gateway.auth.mode=loopback`) is for one user on one host: callers are not authenticated and
`X-Roles` is self-asserted. The gateway logs `event=security_posture` WARN lines at startup for every gap below.

## 1. Authenticate callers
- `gateway.auth.mode=api-key`: keys as SHA-256 hashes; optional `expires-at` and `rate-per-minute` per key;
  `gateway.auth.api-keys-file` (JSON array, re-read within 1 s of a change) revokes a key without a restart.
- `gateway.auth.mode=oidc`: `Authorization: Bearer <JWT>`; RS256/ES256 signature via `jwks-uri`, exact `issuer`,
  `audience`, `exp` (60 s skew); principal from `principal-claim`, roles from `roles-claim`.
- Keep `gateway.auth.loopback-bypass=false` unless the host is single-user.

## 2. Close the direct paths to the providers
Set one random internal token per provider on both sides; the gateway adds it to every upstream call (proxy,
aggregator, event relay) and replaces a client-supplied one.

| Provider | Provider setting | Gateway setting | Header |
|---|---|---|---|
| Dylext | `dylext.mcp.http.token`, `dylext.mcp.http.loopback-bypass=false` | `gateway.providers.dylext-token` | `X-Dylext-Token` |
| Sestacon | `app.security.internal-token`, `app.security.loopback-bypass=false` | `gateway.providers.sestacon-token` | `X-Sestacon-Token` |

With `loopback-bypass=false` a local process without the token gets 401 too. Alternatively bind the providers to
a private network only the gateway can reach; the token is still recommended.

## 3. Audit
Every `/mcp` and `/api/**` request writes one `gateway.audit` line: `principal method path tool status client`
(denied and rate-limited requests included; credentials are never logged). Route that logger to your audit sink.

## 4. TLS
The gateway speaks plain HTTP; terminate TLS in front of it, e.g. nginx:

```nginx
server {
    listen 443 ssl;
    server_name dylext.example.com;
    ssl_certificate     /etc/ssl/dylext.crt;
    ssl_certificate_key /etc/ssl/dylext.key;
    ssl_protocols TLSv1.2 TLSv1.3;
    location / {
        proxy_pass http://127.0.0.1:18070;
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header X-Forwarded-Proto https;
        proxy_read_timeout 120s;
    }
}
```

Bind the gateway to `127.0.0.1` (`server.address`) so only the proxy reaches it.

## 5. Analyzers (Dylext)
`dylext.diagnostics.*` is server configuration only (no tool argument sets a command). An analyzer runs in the
checkout with a timeout and an allow-listed environment (PATH, HOME, locale, TMPDIR, JAVA/GO/PYTHON/NODE paths);
add more with `dylext.diagnostics.env-allow`. Database credentials and tokens of the server are not inherited.
