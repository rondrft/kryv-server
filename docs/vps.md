# On one small machine

How to run the server on one Linux machine of 2 GB, with its certificate, its backups and its checks. The kit is in
`deploy/vps`. Every step here ran on a clean Debian 13 in a virtual machine, with a second one for the backups, a
certificate authority for tests ([Pebble](https://github.com/letsencrypt/pebble)) and a simulated GitHub. What needs a
real provider, a real domain or the real GitHub is in [Not tried yet](#not-tried-yet).

[Deployment](deployment.md) explains the settings, the limits and what the proxy has to do.

## What it is

| Part | What it does |
|---|---|
| `setup.sh` | Prepares the machine. It can run again. |
| `compose.yaml` | PostgreSQL, the server and nginx, each one without permissions that it does not need and with a limit of memory. |
| `start.sh` | Checks the settings, makes a backup, and starts the server or changes its version. |
| `backup.sh` | Encrypted backups in another machine, and how to restore them. |
| `health.sh` | Says what is wrong. It runs every five minutes. |

From outside only three ports answer: 22, 80 and 443. The database has no way out to the internet. nginx gets and
renews its
certificate with its own module, so there is no other program for that. It uses the network of the machine and not the
one of Docker, so that the firewall
applies to it and the server sees the address of each client, also with IPv6.

`setup.sh` changes this:

- SSH only accepts keys. It refuses to continue if no user has one.
- The firewall closes everything but the port of SSH, whichever it is, 80 and 443. It also closes the way that Docker
  opens to its
  containers, which a neighbour in the same network could use to skip the proxy.
- An address that fails five times in SSH waits for an hour, and longer each time.
- Security updates install themselves, and the machine restarts at 4:30 when one needs it. They do not change the
  containers: see [Updating](#updating).
- The logs take 300 MB at most and stay for 30 days.
- The secrets are files in `/etc/kryv/secrets`, which only root can open. It creates the password of the database and
  the one of the
  backups, and a key for the machine of the backups.

## Keep it apart

Use the machine only for this. Docker, the firewall and the restarts belong to this service, and `setup.sh` stops if
Docker already has other settings. If the same provider has something else of yours:

- put it in another project or account of the provider, with its own tokens, so that a token that leaks reaches only
  one;
- use another SSH key, and no private network between them;
- keep the backups in another provider, with a user that only serves for that.

## Before

1. A machine with Debian 13, 2 GB of memory and 20 GB of disk. Add your SSH key when you create it, and check that it
   enters as root or with
   `sudo`.
2. A name, such as `sync.example.com`, with an `A` record to its address, and an `AAAA` one only if it has IPv6.
   Changing the name later breaks every passkey.
3. Another machine or service with SFTP for the backups.
4. An [OAuth App of GitHub](#the-oauth-app-of-github).

## Steps

1. Send the folder, and prepare the machine. **Before closing that terminal, open another one** and check that you can
   still
   enter:

   ```sh
   tar -C deploy/vps -cf - . | ssh root@sync.example.com 'mkdir -p /opt/kryv && tar -C /opt/kryv -xf - --no-same-owner'
   ssh root@sync.example.com /opt/kryv/setup.sh
   ```

   Build the image on your computer and send it too. The machine is small for that, and this way it never has the
   sources:

   ```sh
   ./mvnw verify
   docker build -t kryv-server:0.1.0 .
   docker save kryv-server:0.1.0 | gzip | ssh root@sync.example.com 'gunzip | docker load'
   ```

   The rest is in the machine, as root.
2. Fill in `/etc/kryv/kryv.env`: the name, the version of the image, where the backups go, and
   `KRYV_ACME_TERMS=accepted` once you have read the terms of
   [Let's Encrypt](https://letsencrypt.org/repository/).
3. Write the two values of GitHub, without leaving them in the history of the shell:

   ```sh
   read -rs value; printf %s "$value" > /etc/kryv/secrets/KRYV_GITHUB_CLIENT_ID
   read -rs value; printf %s "$value" > /etc/kryv/secrets/KRYV_GITHUB_CLIENT_SECRET; unset value
   ```

4. Prepare the backups. In the other machine, give a user without a shell the key of `/etc/kryv/backup_key.pub`, only
   for SFTP, in its
   `authorized_keys`:

   ```
   restrict,command="internal-sftp" ssh-ed25519 AAAA... kryv-backup
   ```

   Here, save who that machine is, compare the fingerprint with the one that it has, and create the place:

   ```sh
   ssh-keyscan -t ed25519 backup.example.com > /etc/kryv/backup_host
   ssh-keygen -lf /etc/kryv/backup_host
   /opt/kryv/backup.sh init
   ```

5. **Copy `/etc/kryv/secrets/RESTIC_PASSWORD`, `/etc/kryv/backup_key` and `/etc/kryv/backup_host` to a place outside
   of this machine**, such as a
   password manager. Without the first one nobody can open the backups, and they are for the day when this machine
   does not exist. The
   last one is how the new machine knows that the one of the backups is the real one.
6. `/opt/kryv/start.sh`, `/opt/kryv/backup.sh save`, `/opt/kryv/backup.sh test` and `/opt/kryv/health.sh`. The last
   one has to say
   that everything works.
7. From another computer, `kryv login --server https://sync.example.com`.

## The OAuth App of GitHub

An OAuth App, and not a GitHub App. At <https://github.com/settings/developers>, *New OAuth App*:

| Field | Value |
|---|---|
| Application name | `Kryv`, which is what people see when they sign in |
| Homepage URL | The address of the website |
| Authorization callback URL | `https://sync.example.com/v1/auth/github/callback`, with the name of your server |
| Enable Device Flow | Off. The server does not use it. |

Then *Generate a new client secret*. GitHub shows it once.

There is no permission to choose: the server asks for none, so GitHub only tells it what is public, and it keeps the
number of the user and the name. GitHub says so when a person signs in. Use another app for development, with
`http://localhost:8080/v1/auth/github/callback`.

If the secret gets out, generate another one, write it in its file, run
`docker compose --env-file /etc/kryv/kryv.env up -d --force-recreate server` in `/opt/kryv`, and delete the old one.
Nobody has to sign in again.

## Backups

One each hour, encrypted before it leaves, and kept for 30 days. Once a week the last one is restored in a database that
disappears, and the backups are read again in part. `health.sh` complains if there is none of the last 26 hours, or
if none was restored in 35 days.

Whoever controls this machine can also delete the backups, because it has their key. If the other side offers copies of
its own disk, or folders that only accept new files, turn that on.

**To go back to one** in the same machine: `backup.sh list`, and `backup.sh restore ID`. If it fails or you interrupt
it, the database of
before returns to its place. If it ends, that one stays as `kryv_before_` and the time, every device has to sign in
again, and
[deployment.md](deployment.md#backups) says what each user does. When you no longer need it, delete it, because it
also has the accounts that
somebody deleted since:

```sh
docker exec kryv-database-1 psql -U kryv -d postgres -l
docker exec kryv-database-1 psql -U kryv -d postgres -c 'DROP DATABASE kryv_before_20270101120000'
```

If the machine turns off in the middle, nothing can put it back by itself. The list shows a `kryv_before_`, and that
is the good one: with the server
stopped, `DROP DATABASE kryv`, and then `ALTER DATABASE kryv_before_... RENAME TO kryv`.

Old backups are not deleted while the clock is not synchronized, or if there is one from the future. The service then
fails and says so.

**If the machine is lost**, in a new one: send the folder and the image, run `setup.sh`, put `RESTIC_PASSWORD`,
`backup_key`, `backup_host`, the
settings and the two values of GitHub in their places, and run `start.sh`. It starts empty. Then run `backup.sh list`
and
`backup.sh restore ID` with the last one from before, because the new machine may have already saved an empty one.
With everything at hand it took less than a minute in the test, and two clients went on afterwards.

## Updating

- **The server:** build and send the new image, change `KRYV_VERSION`, and run `start.sh`. It makes a backup first,
  and changes nothing if
  it cannot. The server is away for about 15 seconds, and the clients try again. To go back, write the version of
  before and run `start.sh`; if the new one
  had changed the tables, the old one refuses to start, and the backup of before is the way.
- **nginx and PostgreSQL:** they are fixed by digest in `compose.yaml`, so their security updates **do not arrive
  alone**. Look for them each
  month as [deployment.md](deployment.md#image) says. Another major version of PostgreSQL also needs a backup and an
  empty database.
- **Debian:** alone.

## Looking at it

```sh
/opt/kryv/health.sh
systemctl list-timers 'kryv*'
journalctl CONTAINER_NAME=kryv-server-1 --since today
journalctl -u kryv-health -u kryv-backup -u kryv-restore-test --since today
```

Nobody reads a log that nobody opens. `KRYV_HEALTH_URL` is an address that receives a visit each five minutes only if
everything
works, so what warns is the silence, also when the whole machine is off. Any service that expects a visit serves. It
learns
the address of the machine and nothing else.

## Not tried yet

- **A real provider, a real domain and Let's Encrypt.** With Pebble, nginx got its certificate, kept it after a
  restart and renewed it
  without stopping.
- **The real GitHub.** The whole sign-in ran with a simulated one, which checks the code, the secret and PKCE.
- **IPv6 from another machine.** It listens, and the firewall covers it.
- **Backups in something else than SFTP.** restic knows others, such as S3. They need their credentials in the
  environment of `common.sh`.
- **Many users at once in a machine of this size.**
