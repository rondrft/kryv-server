# Account recovery

There are two different things to lose, and neither helps with the other.

## The way into the account

The account decides who may download the ciphertext. A user can sign in with GitHub, with a passkey, or
with a recovery code.

- **Lost a passkey**: sign in with GitHub or with another passkey, and remove the lost one.
- **Lost GitHub**: sign in with a passkey or a recovery code. The account does not depend on GitHub for
  anything else.
- **Lost or stolen computer**: remove it from another one. If it had been used to sign in shortly before, whoever
  had it could have added a passkey or created recovery codes, which outlive the computer. So also look at the list
  of passkeys and create new codes.
- **Lost everything**: nobody can recover the account. There is no support address that could be deceived
  into giving it to somebody else. A computer that is still signed in keeps working, and the vault on each
  computer never needed the account.

There are eight recovery codes of 100 random bits. Each one works once, creating new ones replaces them,
and the server has only their hashes. A code leads to the same confirmation as any other sign-in.

**Passkeys as the only method.** GitHub can be disconnected only if two passkeys are left, or one and an
unused recovery code. The last passkey cannot be removed below that either. A single passkey is a single
thing to lose, and most are in one phone or one computer.

One case is left: with one passkey and one recovery code, using the code leaves only the passkey. That is
allowed, because whoever is using it has lost something and needs to get in. The application should then
ask to create new codes.

## The contents of the vault

The server has the vault key wrapped twice, with the password and the Secret Key, and with the recovery
key. Whoever loses the password and the recovery key loses the contents, even with full access to the
account. Whoever loses the Secret Key can still use the recovery key. The other direction matters as much:
whoever takes over the account, for example by taking over the GitHub account, gets only ciphertext.
