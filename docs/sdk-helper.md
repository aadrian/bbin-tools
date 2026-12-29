# sdk-helper

For the places where the [SDKMAN](https://sdkman.io) `sdk` client is awkward. Reads installed versions under
`SDKMAN_DIR` and the SDKMAN API; never installs, removes or switches anything. The only write into
`SDKMAN_DIR` is the opt-in `patch on`.

## Install

```
bbin install https://raw.githubusercontent.com/aadrian/bbin-tools/master/any/sdk_helper.clj
```

Needs [babashka](https://babashka.org) and SDKMAN, so Linux, macOS, or Windows via WSL, Cygwin or Git Bash.

## Usage

```
sdk-helper [--verbose | --quiet] list [<text> | <candidate>]
sdk-helper [--verbose | --quiet] patch [on | off | uninstall]
sdk-helper --help | --version
```

`l` is short for `list`. `--verbose` logs details (such as the API URLs) on stderr, `--quiet` (`-q`) only
warnings and errors.

### list

Every available candidate on one line: id (what `sdk install` takes), SDKMAN's default version, name and
homepage. `sdk list` only has the long form (about 640 lines with descriptions, in a pager).

With `<text>`, only candidates whose id or name contains it (case-insensitive):

```
$ sdk-helper list kot
kotlin           2.5.0   Kotlin            https://kotlinlang.org/
kotlintoolchain  0.15.0  Kotlin Toolchain  https://kotlin-toolchain.org
```

Java has no version and no homepage here: SDKMAN's default for it is one vendor's build (Temurin) and its
homepage that vendor's page, not Java's.

### list \<candidate\>

With an exact candidate id (`gradle`, `java`, ...): the same versions table as `sdk list <candidate>`, with
the installed (`*`), current (`>`) and local-only (`+`) markers.

`sdk` pipes the table into `less`, which uses a separate screen, so after `q` the table is gone and cannot be
copied. `sdk-helper` prints it without a pager, so it stays in the terminal scrollback like any other output.

Without this tool: `sdk` uses `$PAGER` when set, so `PAGER=cat sdk list gradle` also keeps the table on the
screen.

### patch

```
sdk-helper patch on          # `sdk list <candidate>` runs `sdk-helper list <candidate>`
sdk-helper patch off         # back to SDKMAN's own table
sdk-helper patch uninstall   # remove flag and hook
sdk-helper patch             # show the state
```

With the patch on, `sdk list <candidate>` (and `sdk l <candidate>`) runs `sdk-helper list <candidate>` and
prints a one-line notice on stderr. Plain `sdk list` stays SDKMAN's detailed list; every other `sdk` command
is untouched.

How it works:

- The hook is `$SDKMAN_DIR/ext/sdkman-sdk-helper.sh`. `sdkman-init.sh` sources `ext/sdkman-*.sh` after its
  own code (SDKMAN's extension hook), so the file can wrap SDKMAN's `__sdk_list` function. Works in bash and
  zsh.
- The first `patch on` installs the hook; `off` keeps it. On and off only create or delete the flag file
  `~/.config/sdk-helper/patch-in` (`$XDG_CONFIG_HOME` respected), which the hook checks on every call. So
  both take effect at once in every open shell that has the hook loaded.
- Shells that were already open when the hook was first installed need it loaded once:
  `source "$SDKMAN_DIR/bin/sdkman-init.sh"`. `patch on` and `patch` say so when needed (the hook exports
  `SDK_HELPER_HOOK=1`, which is how they know).
- If `sdk-helper` is not on the `PATH`, the hook falls back to SDKMAN's list. `patch` warns about this, and
  when a future SDKMAN no longer defines `__sdk_list`.
- `patch uninstall` removes flag and hook. Open shells keep the wrapper until they close, but without the
  flag it calls SDKMAN's list.

`sdk l kot` cannot filter: SDKMAN rejects anything that is not a candidate before the hook runs. Use
`sdk-helper list kot`.

## Settings

Read the same way as `sdk` does:

- SDKMAN lives in `$SDKMAN_DIR`, else `~/.sdkman`.
- API base: `$SDKMAN_CANDIDATES_API`, else `https://api.sdkman.io/2`. Platform: `$SDKMAN_DIR/var/platform`.
- Connect timeout, total timeout and insecure SSL: `sdkman_curl_connect_timeout`, `sdkman_curl_max_time` and
  `sdkman_insecure_ssl` in `$SDKMAN_DIR/etc/config`.

Nothing is cached, like `sdk`: every command asks the API. The candidate ids that decide whether
`list <arg>` is a candidate or a filter come from SDKMAN's own cache `var/candidates` (refreshed by
`sdk update`), else from the API.

## Exit codes

| Code | Meaning |
|---|---|
| 0 | ok |
| 2 | usage: unknown command or option, or no candidate matches the filter |
| 3 | network or SDKMAN API trouble (unreachable, non-200 answer, HTML page from a proxy) |
