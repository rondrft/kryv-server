# Deployment

Nothing here has been deployed yet. These are the conditions that the design assumes.

## Settings

All of them come from the environment, or from a file `.env` where the server starts. Nothing that is
secret belongs in the repository or in the command line, which other users of the machine can see.

| Variable | Meaning |
|---|---|
| `KRYV_PUBLIC_URL` | Address that the clients use, such as `https://sync.example.com`. Without a path or a final slash. Changing it breaks every passkey and every signature that is on its way. |
| `KRYV_DB_URL`, `KRYV_DB_USER`, `KRYV_DB_PASSWORD` | PostgreSQL database. |
| `KRYV_GITHUB_CLIENT_ID`, `KRYV_GITHUB_CLIENT_SECRET` | OAuth App. Without them, signing in with GitHub is off. |
| `KRYV_BIND`, `KRYV_PORT` | Where it listens. By default, `127.0.0.1` and `8080`. |
| `KRYV_FORWARD_HEADERS` | `native` behind a proxy that replaces `X-Forwarded-For`. By default, `none`: behind a proxy everybody would share the limits of one address, and the server warns about it. |
| `KRYV_DB_CONNECTIONS` | Connections to the database, 20 by default. |

## GitHub

Create an OAuth App, not a GitHub App, with the callback `{KRYV_PUBLIC_URL}/v1/auth/github/callback`. It
needs no permission. Use another one for development. If the secret gets out, create a new one and delete
the old one: nobody has to sign in again.

## In front

It needs a proxy with TLS 1.2 or later that:

- replaces `X-Forwarded-For` instead of adding to it, if `KRYV_FORWARD_HEADERS` is on, with the address alone:
  with a port, each connection would count as another address;
- limits the size of the bodies and how long they take, and the connections of each address;
- does not change the path or the query, because they are signed;
- does not log the query of `/v1/auth/`, which has codes that last a few seconds;
- does not cache anything.

With several instances, limit the rate there too.

## Database

Flyway creates and changes the tables when the server starts. The user of the database needs only its own
schema. Connect with `sslmode=verify-full` if it is in another machine, and encrypt the backups: they have
the same metadata as the database.

**Restoring an old backup is visible to the clients.** Their chain is ahead of the server, so they refuse
to continue, exactly as with a server that hides changes. That is on purpose. Keep point-in-time
recovery, and use a backup only if there is nothing else.

A deleted account stays in the backups until they expire. Say so in the privacy policy, with how long.

## Plans

The plan is in the table `account`. There are no payments yet:

```sql
UPDATE account SET plan = 'pro' WHERE id = '...';
```
