# Incoming traffic and live editing

Kyanite can sit in front of the servers you run inside an environment (a web server, an API...), check every request with the
content rules, and let you edit traffic by hand, like Burp Suite. It is a reverse proxy inside the app: no root, no changes to
the server.

```
client ──► Kyanite (public port 8080, rules, TLS) ──► your server (127.0.0.1:3000)
```

## 1. Turn it on

1. Settings > Firewall > **Open ports for the servers of the environments**.
2. Environment > Firewall > **Incoming ports** > **+ Port** (or `kyanite-firewall inbound add`).
   - *Public port*: 1024-65535 (Android does not let apps use lower ones).
   - *Your server listens on port*: where your server really listens, at `127.0.0.1`. It must **not** also listen on the public port.
   - *Network*: on = reachable from other devices (0.0.0.0); off = this device only.
   - *Allowed clients*: addresses or ranges (`192.168.1.0/24, 10.0.0.5`). Anybody else is closed at once, before anything is read.
     Leave it empty only on a network you trust.
   - *TLS*: give a certificate and key (PEM, unencrypted, RSA or EC, inside the environment) and TLS ends in Kyanite;
     your server then speaks plain HTTP and is told the client in `X-Forwarded-For`, `-Proto` and `-Host`.
3. Changes apply at once while the environment runs. Each row shows the URLs to open (the LAN address of the device included).

```sh
kyanite-firewall inbound add --name web --port 8080 --to 3000 --allow 192.168.1.0/24
```

## 2. Rules for incoming traffic

Content rules (Environment > Firewall > Content rules, or `kyanite-firewall content ...`) have a *traffic* setting: any,
only what programs here send out, or **only what arrives at an incoming port**. For incoming traffic a rule can also be limited
to some clients (`--client 203.0.113.0/24`; to let only some clients in at all, use the port's *Allowed clients*) and to a host (`--host api.example.com`, the `Host` the client sent).

| Action  | What it does                                                                         |
|---------|--------------------------------------------------------------------------------------|
| note    | only writes it in the log                                                            |
| block   | answers instead of the server: `--status 404 --body '...' --content-type text/html`   |
| replace | changes the matched text (headers, body, path)                                       |
| header  | sets a header (`--replace 'X-Frame-Options: DENY'`)                                  |

Targets: `path` (request path and query), `url`, `headers`, `body`. **Use `path` for paths**: it also looks at the path the way
the server will read it, so `/%65tc/passwd`, `/a/../etc/passwd`, `//etc/passwd` or `/etc;x=1/passwd` do not get round a rule for `^/etc`.

```sh
# refuse /etc and /.git, answered as a 404 page of your own
kyanite-firewall content add --title 'no etc' --target path --side in --action block \
  --regex '^/(etc|\.git)(/|$)' --status 404 --content-type text/html --body '<h1>Blocked by Kyanite firewall</h1>'

# keep one network out of /admin (a rule with --client only applies to those clients)
kyanite-firewall content add --title 'admin not from there' --target path --side in --action block --status 403 \
  --regex '^/admin' --client '203.0.113.0/24'
```

Rules run in list order and the first BLOCK wins. A rule that blocks or replaces by body holds the whole body (up to 8 MB;
bigger ones pass untouched). A regular expression that takes more than 0.2 s is skipped.

### Try a rule before relying on it

```sh
kyanite-firewall content test --path /%65tc/passwd
# rule "no etc" matched in path (as the server reads it: /etc/passwd)
# => BLOCKED with 404 by "no etc"
kyanite-firewall content test --path /index.html --client 10.0.0.5 --host files.example.org
# => passes (no rule matched)
```

Nothing is sent. The exit status is 1 when the request would be blocked, so it works in scripts.

## 3. Live editing (like Burp)

Settings > Firewall > **Offer to edit traffic live**. Matching requests (and, if you want, responses) are held and Kyanite
notifies you (or opens the editor): you see the raw HTTP, change it and **Forward**, **Drop** (answer with a status and text of
your choice) or **Forward all**. Filters: only incoming, only outgoing or both; only a host; responses on or off.
If nobody answers within the timeout (default 60 s) the message is refused with **504**: nothing unreviewed goes on.
Turning the setting off releases everything that is held.

## 4. Limits worth knowing

- Your server stays reachable on `127.0.0.1:<its port>` for any app on this device. Kyanite protects the public port, not the local one.
- Limits against floods: 512 incoming connections at the same time and 64 per client address.
- Only HTTP/1.x is understood; other protocols on an incoming port are carried byte for byte (no rules apply).
- A server that closes the connection after every answer (HTTP/1.0, for instance `python3 -m http.server`) works; the client just reconnects.
- The firewall only reports outgoing `connect()` from proot. Catching a server's `bind()` transparently (no second port) is planned and would reuse this proxy.
