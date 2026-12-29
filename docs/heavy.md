# heavy

Run builds, test suites and other memory/disk-heavy commands so the desktop stays usable: in a capped,
low-priority systemd scope, only when memory is free, and one at a time per user on the machine.

On a desktop, a build that eats the memory makes systemd-oomd kill the most-squeezed app of the session (often
the browser), not the build. Inside a capped scope the job gets throttled first and is itself the first
candidate.

## Install

```
bbin install https://raw.githubusercontent.com/aadrian/bbin-tools/master/linux/heavy.clj
```

Needs [babashka](https://babashka.org) and Linux with systemd (user instance), cgroup v2 and PSI
(`/proc/pressure`). Elsewhere (macOS, WSL 1, containers without systemd) it refuses with exit 69 and names what
is missing.

## Usage

```
heavy [options] [--] <command> [args...]
heavy status
heavy --help | --version
```

```
heavy ./mvnw test
heavy --mem 6G ./gradlew --no-daemon build
heavy --timeout 0 make -j8
heavy status
```

Options go before the command; the first word that is not an option starts it.

| Option | Meaning |
|---|---|
| `--mem <n>G` | MemoryHigh nG, MemoryMax ceil(n×4/3)G, n from 1 to 256. Default 3G (3G/4G) |
| `--timeout <dur>` | Longest wait for the lock: `30s`, `5m`, `1h`, a plain number of seconds, `0` = fail at once. Default 5m |
| `--force` | Skip the memory/disk/swap checks (not the lock); logged |
| `--` | End of options, for a command named like an option or `status` |

## What it does

1. One job at a time: a kernel file lock in `$XDG_RUNTIME_DIR/heavy/`. A second `heavy` waits up to
   `--timeout`, says for whom and since when, and reports progress every 30 seconds. On timeout it exits
   with 75.
2. With the lock, it checks the machine and refuses (exit 69) when one check fails:
   - memory pressure `some avg10` (`/proc/pressure/memory`) at most 1.00,
   - `MemAvailable` at least MemoryMax + 4G,
   - disks (physical ones only, no loop, ram, zram or dm devices): queue size `aqu-sz` at most 1, read and
     write latency at most 10 ms (counted when a sample has at least 10 operations),
   - swap traffic (in + out) at most 1 MB/s.

   Disk and swap are sampled in 1-second windows and refuse only when 3 windows in a row fail, so a short
   burst passes; an idle machine costs one second. The refusal shows the measured values and the five
   biggest memory users (cgroups of your systemd user instance) or disk users during the samples.
3. Runs the command via `systemd-run --user --scope` in `app.slice`, as unit `heavy-<pid>.scope`, with
   MemoryHigh/MemoryMax, `nice -n 19` and `ionice -c3`. The command sees `HEAVY_SCOPE=<unit>` in its
   environment.
4. When the command ends, processes it left in the scope (daemons such as a Gradle daemon) are stopped and
   listed. The last line shows exit code, duration, peak memory, how often MemoryHigh throttled the job and
   how many processes were killed at MemoryMax, with a hint to raise `--mem` when either happened:

   ```
   heavy: exit 0 after 3m12s, peak 3.9G of 4G, MemoryHigh hit 41x (try --mem 4G)
   ```

Ctrl+C reaches the command through the terminal; heavy waits for it to end and passes its exit code on.
SIGTERM or SIGHUP to heavy stops the scope (exit 143).

A leftover `heavy-*.scope` from a heavy process that was killed blocks new jobs (exit 75); heavy shows its
processes and the `systemctl --user stop` command that ends it.

### Nested calls

A `heavy` inside a `heavy` job (a build script that calls heavy itself) runs its command directly in the outer
scope, under the outer lock and caps. A `--mem` above the outer MemoryHigh gets a notice; the outer caps
apply.

## heavy status

```
$ heavy status
memory   MemAvailable 24.6G, pressure some avg10 0.00   ok for default caps
running  pid 4711 "./mvnw test" in ~/work/app since 13:33:41 (6m10s), 3G/4G, 2.1G in use
waiting  none
orphans  none
log      ~/.local/state/heavy/heavy.log
  ...
```

Memory state against the default caps, the running job, the waiting ones (oldest first), leftover scopes, and
the last five log lines.

## Files

- `$XDG_RUNTIME_DIR/heavy/`: lock, `holder.edn` (the running job), `waiters/` (one file per waiting job).
- `~/.local/state/heavy/heavy.log` (`$XDG_STATE_HOME` respected): one logfmt line per event (`start`, `end`,
  `wait`, `lock`, `timeout`, `refuse`, `force`, `orphan`, `nested`, `nested-end`, `abort`). Rotated to
  `heavy.log.1` at 1 MiB.

## Exit codes

| Code | Meaning |
|---|---|
| the command's own | the command ran (127 if it could not be started) |
| 64 | usage |
| 69 | refused: memory, disk or swap load, or not Linux with systemd user instance, cgroup v2 and PSI |
| 70 | internal error |
| 75 | busy: lock timeout, or a leftover scope of a killed heavy |
| 143 | heavy got SIGTERM or SIGHUP and stopped the scope |
