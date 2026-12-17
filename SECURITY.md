# Security policy

## Supported versions

StonyPerms is released as one family: [`stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate),
[`stonyperms-pumpkin`](https://github.com/andreisugu/stonyperms-pumpkin) and this repository,
`stonyperms-java`. A release names the same version in all three, and only the newest line is
supported: currently **0.4.x**.

The version is derived from git and nothing stores it, so ask the build what it is:

```bash
./scripts/git-version.sh
```

On a running server, Paper and Fabric both list the plugin's version: Paper in its plugin list,
Fabric in the mod list. Every module is built from the same derived string, so the three jars
of a release report the same number. A build reporting `0.0.0-dev+g<sha>` was compiled from a
commit no tag names, which means it is not a release: reinstall from a tagged release before
reporting, because there is no fixed version to upgrade to. See
[`docs/versioning.md`](docs/versioning.md).

## How to report a vulnerability

Report it privately through GitHub. Do not open a public issue, and do not post it in the
Discord.

- **Security** → **Report a vulnerability** on this repository, or open
  <https://github.com/andreisugu/stonyperms-java/security/advisories/new> directly.

Private vulnerability reporting is enabled on all three repositories, so the same form exists
on [`stonyperms-gate`](https://github.com/andreisugu/stonyperms-gate/security/advisories/new)
and [`stonyperms-pumpkin`](https://github.com/andreisugu/stonyperms-pumpkin/security/advisories/new).
Use the repository whose code is at fault; if the problem is in the protocol all three speak,
any of them works and it will be moved.

A report is easier to act on with:

- the version from above, and which jar you installed — `paper`, `fabric` or `core`;
- the config in effect before it is edited to remove the token, `paper/config.yml` or
  `fabric/stonyperms.json`, with tokens and addresses redacted;
- the smallest sequence of commands or API calls that shows the problem, and what the server
  logged;
- whether `write.enabled` was on, since a mutating path runs only then.

Never send a working write token. A token is the one thing this plugin handles that must not
travel in a report.

## What to expect

This is a small project, so the timing is best-effort rather than a service level. The order
is:

1. An acknowledgement that the report arrived.
2. An assessment of whether it is in scope, how severe it is, and which versions carry it.
3. A fix on `main`. Because the three repositories are released in lockstep, a fix here is
   usually tagged together with the two siblings, since the wire format they share is what
   changed.
4. An advisory published with the fix. The report stays private until then, so there is a
   window where the fix exists on `main` and the issue is not public yet; that is deliberate.

You are credited in the advisory unless you would rather not be.

## Out of scope

These are real problems, but this repository is not the place to fix them, and a report about
one will be closed with a pointer.

- **A token pasted into a config, committed, or shared.** The bridge reads tokens from config
  and from token files by design, and that includes the single-line requirement on the backend
  side: a plugin that copied a proxy's multi-line rotation file verbatim is a configuration
  mistake, not a flaw. A token in a public repository, a screenshot or a pasted log is a leaked
  credential: rotate it, do not report it.
- **A misconfigured server.** Port `8737` reachable from the internet, `write.enabled` turned on
  for a gameplay backend, a write token on a server that only reads, an ops bypass left in place
  on a Fabric server with `applyToOps: false`: all of these are configuration, and
  [`docs/security.md`](docs/security.md) describes the intended form. A finding that begins
  "with writes enabled and the port exposed" is a deployment choice, not a vulnerability in this
  code.
- **Vulnerabilities in Paper, Fabric or Minecraft.** This is a plugin that runs inside a server;
  a flaw in the server, in Bukkit's permission API, in the mod loader or in world handling
  belongs to that project. The same goes for a behaviour that only appears outside the versions
  this repository supports.
- **Vulnerabilities in Gate or Pumpkin.** The siblings run on those hosts, and a flaw in a host
  cannot be patched from an adapter. Report it to the platform.
- **Third-party dependencies.** Anything coming from a module in a `build.gradle.kts` —
  PlaceholderAPI, VaultAPI, `fabric-permissions-api`, the JDBC drivers, HikariCP — is the
  upstream project's to fix: report it there, and open an issue here only when this repository
  needs to bump past a version that is still vulnerable.
