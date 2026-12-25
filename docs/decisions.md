# Decisions

**No passwords.** People sign in with GitHub or with a passkey. The server has no password to lose, and
the master password of the vault never gets here in any form.

**The numeric id of GitHub is the account.** A user name can be released and taken by somebody else. It
is stored only to show it, and a test checks that whoever takes it gets another account.

**No scope.** Without scopes, GitHub gives only the public profile, which has the id. The token is used
once for that and forgotten.

**The browser confirms.** After GitHub or the passkey, a page says which computer will be connected and
as whom. Otherwise a page of somebody else could start a sign-in that GitHub accepts without asking.

**The code goes to 127.0.0.1.** The client chooses only the port. There is no redirect address to
validate, so there is no way to send a code anywhere else.

**Signed requests instead of a challenge.** Each request is signed by the device, with the time and a
number used once. A challenge would prove the same with one more round trip. A stolen token is useless
without the key, which never leaves its device.

**Refresh tokens.** The first design had only one long token. A short one and another that changes each
time limit how long a copy lasts, and reusing an old one reveals that there is a copy. The device can
repeat a renewal until it uses the answer, because the answer can get lost.

**The chain is of the clients.** The server checks that each push continues the last one, but the links
have a code that it cannot compute. A server that hides, changes or reorders something is noticed by the
clients, not by itself.

**One change of an account at a time.** A push locks the row of the account. It makes the limits exact
and the order total, and only the devices of one person wait for each other.

**Limits only here.** Free has 5 projects, 2 devices and 30 days of previous values. Pro has 100
projects, 20 devices and 365 days. An account over its limits, because its plan became smaller, keeps
everything and can change it, but cannot add more. There are also limits of bytes and records, only to
stop abuse. The bytes include the links of the chain, which are never deleted, and the size of a link
depends on its records. There are no payments: the plan is a column.

**A lost computer does not block the account.** With no room for another device, signing in shows the
devices and lets choose the one to replace. Otherwise, whoever lost both computers could never come back.
There are five minutes to choose, however many times it asks.

**A sign-in is as old as its proof.** What needs a recent sign-in counts from the moment in which GitHub or
the passkey answered, not from the end.

**The vault key changes all at once.** The new contents wait apart, where no other device sees them, and one
transaction replaces everything if nobody sent anything in the meantime. Changing it record by record would leave
the others with a mix that they cannot read, for as long as a cut lasts. The limits of space apply
to each of them apart, so an account can take twice its space until the change ends. What nobody finished is
deleted after a day.

**Contents are removed when the user stops synchronizing.** The rows stay without contents, because the
chain names them. Deleting the account deletes the rows too.

**License.** AGPL-3.0, so that whoever offers a changed server also offers its changes.
