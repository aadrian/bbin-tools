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

## macOS

None yet.

## Contributing

Each tool is developed in its own repo and copied here on release (`bb publish <tool-dir> <platform>`).
Pull requests are welcome; they are ported back by hand.

## License

MIT, see [LICENSE](LICENSE).
