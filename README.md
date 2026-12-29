# bbin-tools

Single-file [babashka](https://babashka.org) scripts, installable with [bbin](https://github.com/babashka/bbin).

| Tool | Version | Platform | What it does |
|---|---|---|---|
| [sdk-helper](#sdk-helper) | 0.1.0 | any (needs SDKMAN) | Short candidate list and pager-free versions table for SDKMAN |
| [heavy](#heavy) | 0.1.0 | Linux | Runs heavy commands capped and low-priority, only when memory is free |

Each tool is one file; install it by its raw URL. The command is named after the file (`foo_bar.clj` installs
as `foo-bar`).

Tools are grouped by platform. A `linux/` or `macos/` tool refuses on other platforms with a message and a
non-zero exit.

Changes per version: [CHANGELOG.md](CHANGELOG.md).

## Any platform

### sdk-helper

For the places where the [SDKMAN](https://sdkman.io) `sdk` client is awkward. Reads installed versions and
the SDKMAN API; never installs, removes or switches anything.

```
bbin install https://raw.githubusercontent.com/aadrian/bbin-tools/master/any/sdk_helper.clj
```

```
sdk-helper list            # every candidate on one line: id, default version, name, homepage
sdk-helper list kot        # only candidates whose id or name contains "kot"
sdk-helper list gradle     # the versions table of `sdk list gradle`, without a pager
sdk-helper patch on        # `sdk list <candidate>` runs `sdk-helper list <candidate>`; `patch off` undoes it
```

`patch on` writes a hook into `$SDKMAN_DIR/ext/` (bash and zsh) and a flag file under `~/.config/sdk-helper/`;
`patch uninstall` removes both. Needs SDKMAN, so Linux, macOS, or Windows via WSL, Cygwin or Git Bash.

Details: [docs/sdk-helper.md](docs/sdk-helper.md).

## Linux

### heavy

Run builds, test suites and other memory/disk-heavy commands so the desktop stays usable: in a capped,
low-priority systemd scope, only when memory is free, and one at a time per user on the machine.

```
bbin install https://raw.githubusercontent.com/aadrian/bbin-tools/master/linux/heavy.clj
```

```
heavy ./mvnw test
heavy --mem 6G ./gradlew --no-daemon build
heavy status
```

Needs systemd (user instance), cgroup v2 and PSI (`/proc/pressure`). Elsewhere (macOS, WSL 1, containers
without systemd) it refuses with exit 69 and names what is missing. `heavy --help` lists options and exit codes.

Details: [docs/heavy.md](docs/heavy.md).

## macOS

None yet.

## Related tools

| Tool | What it does |
|---|---|
| [tmux-bash-completion](https://github.com/aadrian/tmux-bash-completion) | Bash completion for tmux, generated from tmux's own usage for every command and flag |
| [tmux-pair](https://github.com/aadrian/tmux-pair) | A shared, auditable shell for you and an AI agent: you watch every command, step in at any time, and keep a record of who ran what |

## License

MIT, see [LICENSE](LICENSE).
