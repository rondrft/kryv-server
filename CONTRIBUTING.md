# Contributing

Report security problems in private, as [SECURITY.md](SECURITY.md) explains.

Run `./mvnw verify` before a pull request. It needs Java 21 and nothing else: it downloads a PostgreSQL for the
tests. If you change something that the client uses, run also the tests of the client that need a server, which
`docs/development.md` of [Kryv](https://github.com/rondrft/kryv) describes.

- Code, comments and documents are in English. Comments explain why, not what.
- The message of a commit says what it does, as an order: "Limit the size of a request".
- A migration that is already in the main branch never changes. Add another one.
- The log never has tokens, keys, encrypted data, names or addresses of users. A test looks for them.
- Tests use values that are obviously fake.
- A new dependency needs a reason.

Contributions are accepted under the [license](LICENSE) of the project.
