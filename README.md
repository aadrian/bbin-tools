# bbin-tools

Single-file [babashka](https://babashka.org) scripts, installable with [bbin](https://github.com/babashka/bbin).
Each tool is one file; install it by its raw URL. The command is named after the file (`tmux_pair.clj` installs
as `tmux-pair`).

Tools are grouped by platform. A `linux/` or `macos/` tool refuses on other platforms with a message and a
non-zero exit.

## Any platform

None yet.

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
