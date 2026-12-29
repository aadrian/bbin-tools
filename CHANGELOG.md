# Changelog

Newest first. Each entry names the tool, its version and what changed for its users.

## 2026-12-29

- Added heavy 0.1.0 (Linux): runs memory/disk-heavy commands in a capped, low-priority systemd scope,
  only when memory is free, one at a time per user.
- Added sdk-helper 0.1.0 (any platform, needs SDKMAN): one-line candidate list, versions table without
  a pager, and `patch on` to route `sdk list <candidate>` to it (bash and zsh).
