# Kryv server

Accounts and synchronization for [Kryv](https://github.com/rondrft/kryv), a local vault for the
environment variables of your projects.

The server never sees a variable, a name or a path. It stores what the devices encrypt, in the order in
which they send it, and what it needs to know who may read it. [The threat model](docs/threat-model.md)
says exactly what it can see and what it can still do.

**Experimental, and not externally audited.** Nobody outside of the project has reviewed the code or the protocol.
To run one, [docs/vps.md](docs/vps.md) has every step for a small machine.

## Run it on your computer

It needs Java 21 or later, and `unzip` for `mvnw` in a Unix shell: the checksum is the one of the zip. To try it without GitHub nor a database:

```
./mvnw test-compile exec:java
```

It starts a throwaway PostgreSQL and a simulated GitHub where you choose who you are, and prints its
address after `READY`. Everything disappears when it ends. Anyone who can reach it can be anyone, so it
only listens on your computer.

With a real database and the real GitHub:

1. Create a PostgreSQL database and a user for it.
2. Create an OAuth App at <https://github.com/settings/developers>. The callback URL is
   `http://localhost:8080/v1/auth/github/callback`.
3. Copy `.env.example` to `.env` and fill it in.
4. Run `./mvnw spring-boot:run`.

With Docker, `docker compose up --build` starts the server with a throwaway database. Signing in with GitHub
is off there: use the first way to try it with a client.

For anything else than your computer, read [the deployment notes](docs/deployment.md).

## Check it

```
./mvnw verify
./mvnw org.owasp:dependency-check-maven:check
```

The first one runs the tests, against a real PostgreSQL that it downloads as a dependency, and the
static analysis. The second one looks for known
vulnerabilities. It needs a key of the National Vulnerability Database in `NVD_API_KEY`: without one, the
database refuses most requests. `osv-scanner scan -L pom.xml` is an alternative without a key.

## Documents

- [API](docs/openapi.yaml)
- [Decisions](docs/decisions.md)
- [Threat model](docs/threat-model.md)
- [Account recovery](docs/account-recovery.md)
- [Deployment](docs/deployment.md)
- [On one small machine](docs/vps.md)

## Contributing

[CONTRIBUTING.md](CONTRIBUTING.md) has the checks and the rules, and [SECURITY.md](SECURITY.md) how to report a
vulnerability in private.

## License

[AGPL-3.0](LICENSE). The client is MIT or Apache-2.0.
