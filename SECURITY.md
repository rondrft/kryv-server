# Security

## Reporting a vulnerability

Please do not open a public issue. Use **Report a vulnerability** in the **Security** tab of the repository on
GitHub, which only the maintainers can read. Include the commit, the impact and the steps to reproduce it, on a server
of your own. Do not test on the server of somebody else, and never include data of users.

A maintainer answers as soon as possible and tells you what happens next. This is a small project, so there is no
promised time and no reward. Please wait for a fix before publishing the details; if 90 days pass without one,
publish them. The notice of the fix names you if you want.

There is no stable release: only the latest commit of the main branch receives fixes. The server has not had an
external audit.

[The threat model](docs/threat-model.md) says what the server can see, and what a hostile one can do. That it can see
sizes, times and addresses is known.
