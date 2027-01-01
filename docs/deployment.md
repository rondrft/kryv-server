# Deployment

[On one small machine](vps.md) has a kit that does most of this, step by step.

Nothing here has served a real user yet. The steps ran on one Linux machine with Docker 26.1, PostgreSQL 18.7 and nginx
1.30.9, with throwaway data and clients on Windows, where `./mvnw verify` ran too. What nobody has tried is at the end,
in [Not tried yet](#not-tried-yet).

## Settings

All of them come from the environment, from mounted files or, by hand, from a file `.env` where the server
starts. Nothing that is secret belongs in the repository, in the image or in the command line, which other
users of the machine can see.

| Variable | Meaning |
|---|---|
| `KRYV_PUBLIC_URL` | Address that the clients use, such as `https://sync.example.com`. Without a path or a final slash. Changing it breaks every passkey and every signature that is on its way. |
| `KRYV_DB_URL`, `KRYV_DB_USER`, `KRYV_DB_PASSWORD` | PostgreSQL database, such as `jdbc:postgresql://db.example.com/kryv?sslmode=verify-full&sslrootcert=/etc/kryv/database-ca.pem`. The password never goes in the address. |
| `KRYV_GITHUB_CLIENT_ID`, `KRYV_GITHUB_CLIENT_SECRET` | OAuth App. Without them, signing in with GitHub is off. |
| `KRYV_BIND`, `KRYV_PORT` | Where it listens. By default, `127.0.0.1` and `8080`. The image listens on every address of its container. |
| `KRYV_FORWARD_HEADERS` | `native` behind a proxy that replaces `X-Forwarded-For`. By default, `none`: behind a proxy everybody would share the limits of one address, and the server warns about it. The proxy has to reach the server from a private address, or the header is ignored. |
| `KRYV_CONNECTIONS` | Open connections of clients, 2000 by default. |
| `KRYV_DB_CONNECTIONS` | Connections to the database, 20 by default. |
| `KRYV_MIGRATE` | `auto` changes the tables when it starts. `check` only checks that they are the ones of this version. |
| `KRYV_LOG_FORMAT` | `logstash`, `ecs` or `gelf` for a line of JSON for each event. Nothing for text. The image uses `logstash`. |
| `KRYV_SECRETS` | Folder where each file is a variable, `/run/secrets` by default. |
| `KRYV_ENV_FILE` | Another name for `.env`. The image reads none. |

**Secrets as files.** A file called `KRYV_DB_PASSWORD` in the folder of `KRYV_SECRETS` is the same as the
variable. This is how Docker and Kubernetes mount secrets, and it keeps them out of `docker inspect` and of
the environment of the process. If both exist, the environment wins.

**Mistakes.** The server checks its settings before anything else and does not start if something is wrong. It
names every variable at once and never shows a value. None of these variables can have `${` in it, because it
would be taken for the name of another one. The exception is `KRYV_LOG_FORMAT`, which is read before and shown if
it does not exist.

## Image

`Dockerfile` builds an image that runs as user 10001 and writes only to `/tmp`. Run it
with a read-only file system, a `/tmp` in memory, no capabilities and `no-new-privileges`, as `compose.yaml`
does. That file is only to try the server on one computer: its database disappears.

```
./mvnw verify
docker build -t kryv-server .
docker compose up --build
docker compose down -v
```

The image is built without tests, so run the first command before.

The base images are fixed by digest, so nothing changes without a commit, and security updates do not arrive
alone either. Java is copied from the image of Temurin to a clean Alpine, because that one is published more often.
At least each month, look for the new digests, change them, and look for known vulnerabilities:

```
docker buildx imagetools inspect eclipse-temurin:21-jdk-alpine
docker buildx imagetools inspect eclipse-temurin:21-jre-alpine
docker buildx imagetools inspect alpine:3.25
docker save kryv-server -o image.tar
docker run --rm -v "$PWD:/work" aquasec/trivy image --input /work/image.tar
```

## Health

| Path | Meaning |
|---|---|
| `/health/live` | The process answers. Restart it if this fails. |
| `/health/ready` | It can also use the database, and it is not stopping. Send it no requests if this fails, but do not restart it: that does not repair a database. |

They say only `ok` or `unavailable`. Without the database, `/health/ready` answers in 3 seconds, so wait at least 5
for it. They count for the limits of the address that asks. The proxy does not need to publish them.

## Stopping

With `SIGTERM` the server stops accepting connections, lets what it is answering end for up to 30 seconds, and
closes. Give it 40 before killing it. Killing it loses no confirmed change: each push is one transaction, and a
client that got no answer recognizes its own changes later.

## Logs

One line for each request, with the method, the pattern of the route (`/v1/devices/{id}`), the status and the
time. The answer has the id of the request in `Kryv-Request`, and so does every line that it writes, so a user can
report a problem with that alone.

There are no addresses, accounts, paths, queries, tokens, names or contents in them, and errors have the class
and the place without the message. The exception is the connection to the database: its errors have the address of the database, never its
password. Do not raise the level of `org.springframework.web`, `org.springframework.jdbc`
or `org.apache.coyote`: at more detailed levels they write tokens.

## GitHub

The settings and the way of the browser were tried with a simulated provider. The real one is in
[Not tried yet](#not-tried-yet).

## Limits

What the server does alone:

| Limit | By |
|---|---|
| 600 requests a minute, and 64 at once | Address, or network of 64 bits in IPv6 |
| 30 a minute to sign in or renew, and 5 with a recovery code | Address |
| 300 requests a minute, 60 of them to send changes and 10 to replace the keys | Device |
| 1200 requests a minute | Account |
| 2 synchronizations at once, and 64 among everybody | Account |
| 16 KiB for each body, or 3 MiB to send changes | Request |
| 8 seconds to start a body, then at least 16 KiB each second, and 60 in total | Request |
| 10 seconds for the headers | Connection |

Counting by device and account starts after the signature, so nobody can use up the limits of somebody else.
They are in memory: with several instances each one allows as much, and restarting forgets them.

## In front

It needs a proxy with TLS 1.2 or later that:

- replaces `X-Forwarded-For` instead of adding to it, if `KRYV_FORWARD_HEADERS` is on, with the address alone:
  with a port, each connection would count as another address;
- limits the connections of each address, and the requests if there are several instances;
- receives the whole body before passing it on, with a limit of 3 MiB, so that slow clients wait there;
- does not change the path or the query, because they are signed;
- does not log the query of `/v1/auth/`, which has codes that last a few seconds, nor addresses for longer
  than needed;
- does not cache or compress anything;
- is the only one that can reach the port of the server.

With nginx, in a file of `conf.d`. If it runs in another container, `proxy_pass` has the address of the server:

```nginx
# Whoever has one IPv6 address usually has the whole network of 64 bits, so that is what counts.
map $binary_remote_addr $kryv_client {
    default $binary_remote_addr;
    "~^(?<network>[\s\S]{8})[\s\S]{8}$" $network;
}
limit_conn_zone $kryv_client zone=kryv_open:10m;
limit_req_zone $kryv_client zone=kryv_rate:10m rate=20r/s;
# Without the path, which can have the id of a device, or the query. The last value finds the line of the server.
log_format kryv '$time_iso8601 $request_method $status $request_time $upstream_http_kryv_request';

server {
    listen 80;
    listen [::]:80;
    server_name sync.example.com;
    server_tokens off;
    # The usual format has the address and the whole query.
    access_log off;
    error_log /var/log/nginx/kryv-error.log crit;
    return 301 https://sync.example.com$request_uri;
}

server {
    listen 443 ssl;
    listen [::]:443 ssl;
    http2 on;
    server_name sync.example.com;
    server_tokens off;
    ssl_certificate /etc/ssl/kryv/cert.pem;
    ssl_certificate_key /etc/ssl/kryv/key.pem;
    ssl_protocols TLSv1.2 TLSv1.3;
    access_log /var/log/nginx/kryv.log kryv;
    # Less serious errors come with the address and the whole query.
    error_log /var/log/nginx/kryv-error.log crit;

    client_max_body_size 3m;
    client_body_timeout 15s;
    client_header_timeout 10s;

    location /health/ { return 404; }
    location / {
        # The clients wait when they get this one, and take any other for a failure.
        limit_conn_status 429;
        limit_req_status 429;
        limit_conn kryv_open 32;
        limit_req zone=kryv_rate burst=60 nodelay;
        # Without anything after the port, so that the path arrives as it was signed.
        proxy_pass http://127.0.0.1:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header X-Forwarded-Proto https;
        proxy_read_timeout 75s;
    }
}
```

Its limit of time for a body is between two reads, so a client that sends a byte every few seconds keeps its connection.
The limit of connections for each address is what stops it: it can hold 32, and never reaches the server.

A normal client does not notice these limits. Over them it gets a 429, and tries again later.

Protection from a large attack belongs further out, in the network of the provider. Nothing here helps when the
line is full.

## Database

The user of the database needs only its own schema. If it is in another machine, connect with
`sslmode=verify-full` and with `sslrootcert`, which names the certificate of whoever signed the one of the database.
Without `sslrootcert` the server does not start. Mount that file in the container, outside of `/run/secrets`.

**Changing the tables.** Flyway does it when the server starts, before the first request. Each change is a
transaction: if it fails, nothing changed and the server does not start. Several instances can start at once,
because the first one takes a lock. A server refuses tables that are newer than it, so going back to an older
version needs the backup of before.

To give the server a user that cannot change tables, run one instance with the owner of the schema and
`KRYV_MIGRATE=auto` for each version, and the rest with `KRYV_MIGRATE=check` and this user. Write its password with
`\password kryv_app` in `psql`, and give the permissions again after each version that adds tables:

```sql
CREATE ROLE kryv_app LOGIN;
GRANT USAGE ON SCHEMA public TO kryv_app;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA public TO kryv_app;
REVOKE INSERT, UPDATE, DELETE ON flyway_schema_history FROM kryv_app;
```

While instances of two versions run at once, the older ones can fail to write after the tables change. They damage
nothing, and the clients try again. Stop them first if you do not want that.

Before each version, make a backup.

## Backups

The database is everything: the server keeps no files. These scripts need `pg_dump`, `pg_restore` and `psql`, of the
version of the database or later. The address goes in `DATABASE` without a password, because the other users of the
computer see the arguments of a program. The password goes in the file that `PGPASSFILE` names, which only its owner
can read:

```
export PGPASSFILE=/etc/kryv/pgpass    # host:port:*:user:password
DATABASE=postgresql://kryv@db.example.com:5432/kryv tools/backup.sh kryv.dump
```

To restore it, create an empty database, and start one server on it with `KRYV_MIGRATE=check` before opening it to
anybody:

```
createdb --host=db.example.com --username=kryv kryv_new
DATABASE=postgresql://kryv@db.example.com:5432/kryv_new tools/restore.sh kryv.dump
```

- Only its owner can read the backup. It has no contents that can be read, but it has the same metadata as the
  database and the wrapped keys, which are what somebody would use to guess passwords. Encrypt it before
  taking it to another place.
- It has no permissions of other users. Give again the ones of a server that uses `KRYV_MIGRATE=check`.
- A backup that was cut restores nothing, and a database that has something is never touched.
- Restore one each month. A backup that nobody restored is a hope.
- Keep them for a fixed time. A deleted account stays in them until they expire, so say in the privacy policy how
  long that is.

If the backup is the last state that the clients saw, they go on as if nothing had happened.

**Restoring an old backup is visible to the clients.** Their chain is ahead of the server, so they refuse
to continue, exactly as with a server that hides changes. That is on purpose. Use the newest point that there
is, and an old backup only if there is nothing else.

**It also brings back what was revoked since then.** Devices, passkeys and recovery codes that were removed after
the backup work again. Restore it with `tools/restore.sh --end-sessions`, so that every device needs the browser to
come back. Then tell the users to look at their devices and passkeys.

**What each user has to do after an old backup**, also if it is from before a change of the vault key. No computer
loses what it has:

1. In the computer with the latest values, sign in again with `kryv login`. If the plan has no room, choose the old
   entry of that same computer. Synchronizing still fails.
2. There, delete the account with `kryv account delete`, and turn it on again with `kryv login`. It gives a new
   Secret Key.
3. In each of the others, sign in with `kryv login` and the new Secret Key, and synchronize. A value that was only there
   stays as a conflict, with both sides.

## Plans

The plan is in the table `account`. There are no payments yet:

```sql
UPDATE account SET plan = 'pro' WHERE id = '...';
```

## Not tried yet

- **The real GitHub.** Create an OAuth App, not a GitHub App, with the callback
  `{KRYV_PUBLIC_URL}/v1/auth/github/callback`. It needs no permission. Use another one for development. If the
  secret gets out, create a new one and delete the old one: nobody has to sign in again.
- **A real domain and its certificate.** The kit for one machine got and renewed one from a certificate authority for tests.
- **Passkeys through the proxy**, which need that domain.
- **Continuous archiving with point-in-time recovery**, from the provider or with a tool such as pgBackRest. Without
  it, whatever came after the last backup is lost, and the clients notice.

- **Another architecture than x86-64**, Kubernetes, and several instances behind one proxy.
