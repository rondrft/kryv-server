# Threat model

## What the server has

| It has | Why |
|---|---|
| Numeric id and user name of GitHub | To know whose account it is, and to show it. |
| Names of the devices, when they were added and last seen | To show them to their owner. |
| Public keys of the devices and hashes of the tokens | To check the requests. |
| Vault key, wrapped twice | To restore on a new computer. |
| For each record: a random-looking id, the id of its project, a revision, whether it is deleted or a previous value, its size rounded up, and when it changed | To detect conflicts and count for the plan. |

So it knows how many projects somebody has, how many variables, and when they change. It does not know
any name, value, path, remote address or note. The ids of the records are computed by the clients with a
key, so they do not match the ones in the repositories.

It has no email address, and stores no IP address. Rate limits keep addresses in memory for a time. What
the proxy in front of it stores is up to whoever runs it.

## Who could attack

**Somebody without an account.** Everything needs a session, except the pages to sign in, and a test
fails if a new method forgets it. Every request is limited in size and rate before anything else, and a
large body is read only for somebody with a session. An IPv6 network of 64 bits counts as one address, and
a range of 48 bits as ten.

**Another user.** Every query has the account of the session. What belongs to somebody else answers the
same as what does not exist. An account synchronizes two things at once at most, and waits without using
a connection of the database, so it cannot take the place of the others. There are 64 turns for everybody, so many
accounts together could take them all, as could anybody who reads the answers slowly. The proxy has to limit the
connections of each address.

The number of projects is a limit for the client as it is: one that somebody changes can hide projects inside others
or mark them as deleted. The limits of size and of records do not depend on that.

**Somebody with a stolen token.** It is useless without the key of its device: every request is signed. The
signature covers the body, so until the body arrives, some seconds at most, they can take a turn of the account.
A captured request works once, and it was already used. TLS protects them in the first place.

**Somebody with a copy of the database.** There are no usable tokens, codes or passwords, only hashes of
random values. The wrapped keys can be attacked by guessing the password. With the Secret Key, which is
the default, that is hopeless. Without it, it depends on the password, with Argon2id for each guess.

**Somebody who takes over the GitHub account.** They can sign in, see the metadata, download ciphertext,
revoke devices and delete the account. They cannot read anything. The owner sees the new device. If they
approved a sign-in and did not finish it, it ends in minutes, and at once when the owner removes a device
or changes a way to sign in.

**Somebody who deceives the user into signing in.** The code always goes back to the computer of the
browser, so the attacker does not receive it, and it needs a verifier that only the client that started
has. The confirmation page names the computer.

**Somebody with a stolen computer.** Until its owner removes it, it is a device like any other: if the vault is
unlocked, or the thief knows the password, they can read everything and send changes. If it is locked they have
ciphertext, and the keys of the device are inside. What needs a recent sign-in is refused, unless the browser is
still signed in to GitHub.

Once it is removed, the next request fails, a sign-in that it had not finished ends, and it receives nothing
new. It keeps the copy of the vault that it had, with the vault key inside. That key also opens what
the others write later, if the thief gets it from somewhere else, such as a copy of this database. Changing the
vault key closes that: the server replaces the contents and the wrapped keys in one transaction, deletes the
previous ones, and refuses whatever names the previous key. Copies of the database made before still
have them, for as long as the backups last.

**The server itself, or whoever controls it.** It cannot read or change the contents without the clients
noticing. It can still:

- deny the service, or delete everything;
- show old data to a device that has never synchronized, which cannot know that there is more, although
  it shows the date of the last change;
- hide the changes of a device from another one for as long as it wants, without showing anything false;
- keep what it was told to delete: contents, wrapped keys, and devices that were removed;
- go on serving a device that was removed, and hide from the others that the vault key changed. If it also
  has the vault key from that device, it can read and write what the others send under that key, until they
  receive the new one;
- give a device that accepts a new vault key an older state under that key, as it can with a new device;
- see the metadata above, and who asks for what and when;
- register a device of its own, which gives it nothing that it did not have.

## What is assumed

- **TLS in front.** The server speaks plain HTTP on a local address, and refuses a public address that is
  not https. Its cookies only work over TLS.
- **The proxy sets the forwarding headers**, if they are used. Otherwise rate limits count invented
  addresses.
- **One instance.** Rate limits are in memory. Everything else works with several.
- **The clock is right** within five minutes. A client that is wrong learns the time and corrects it.
- **The certificate authority is honest.** Whoever can fake the site is in the place of the server, so
  they are no worse than the last case above.

## What it does about the rest

- Tokens, codes and tickets are 256 random bits, compared by their hash. They are never logged, and the
  types that have them hide them in their text.
- Errors have a code and nothing else. Unexpected ones log the class and the place, not the message.
- The log of security events has a kind, a time and ids. It lasts 90 days, or until the account is deleted.
  The name of a device that was removed lasts the same. Its public key stays, so that nobody can register it again.
- No other site can call it: there is no CORS, and requests with a session need headers that a page of
  another site cannot send. The pages have a strict content policy, and the confirmation has a token. The
  form of the recovery code does not: its cookie is not sent from another site, but it would be from
  another subdomain, so **do not put anything untrusted in the same domain**.
- Asking to sign in again protects from an unlocked computer only in part: if the browser has a session of
  GitHub, it can answer without asking anything. A passkey always asks.
- Recovery codes, the only thing that somebody could type by guessing, have 100 bits and their own limit.
- The address to add a passkey has its ticket after the `#`, which does not reach the logs.
- Passkeys need the verification of the user, because they are enough to sign in. A counter that goes
  back is refused and recorded.
