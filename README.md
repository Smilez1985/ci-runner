# ci-runner

A device that answers "is this commit good?" — and keeps answering when nobody
is looking at a chat.

A CI proof run today starts inside an agent session: a turn spawns the script,
the script finishes ten minutes to two hours later, and it dies with the
session if the session ends first. Measured: three runs lost in one night, one
of them silently at 03:13; a proof that should take minutes took five hours
because it shared a session with everything else.

ci-runner is the opposite shape. It is an app on the device that **owns the
process tree** — started by the system, not by a turn. It takes a job over a
small HTTP interface, unpacks the repository into a throwaway directory, runs
the repository's own proof script unchanged, and hands back the result.

**Status: scaffold.** Design, roadmap and this README exist. There is no code
yet and nothing here claims to work.

## The shape

```
caller ──(MCP over HTTP, token)──▶ ci-runner (app, foreground service)
                                      │  owns a sandbox
                                      ├─ job dir, unpacked from a git bundle
                                      ├─ pinned toolchain, no network
                                      └─ runs: sh ci/beleg_abschluss.sh <sha>
                                   ◀── rc, duration, proof JSON
```

Five tools, one job at a time by default:

| Tool | Does |
|---|---|
| `ci_starten` | Takes a git bundle and a commit; returns a job id |
| `ci_stand` | State, current step, elapsed seconds, last line |
| `ci_ergebnis` | Exit code, duration, the proof JSON, the end of the log |
| `ci_abbrechen` | Stops a running job |
| `ci_kapazitaet` | Cores, free memory, running jobs, limit |

Names are the caller's language (German) because the first caller is written
in it; the interface is stable, not bilingual.

## What it deliberately is not

- **Not a CI server.** No web UI, no build matrix, no history browser, no
  triggers. A job is submitted and its result is collected.
- **Not a code host.** It receives a bundle, runs it, answers. It never pushes,
  never publishes, never decides whether a change is good.
- **Not multi-device.** The first target is one device, and the app promises
  what was measured there. Paths are configurable so another device is a
  configuration question, not a rewrite.
- **Not a sandbox for hostile code.** A bundle comes from a participant on an
  allow list. It is untrusted in the sense of "do not let it touch what we
  own", not in the sense of a security boundary against an adversary.

## Requirements

- An Android environment on the device with a foreground-service mechanism,
  start on boot, and root (used only to keep the sandbox mount alive).
- A PRoot + Alpine userland, aarch64, matching the one the callers use — so
  that "green there" means the same userland as "green here".
- The pinned tools inside that userland: the versions the repository pins, not
  whatever is current.

## Documents

- [docs/design.md](docs/design.md) — the interface, the job lifecycle, the
  environment contract, limits, failure model.
- [docs/roadmap.md](docs/roadmap.md) — the rules for this file and the
  decisions that shape the first code.
- [docs/changelog.md](docs/changelog.md) — what changed.

## License

MIT, see [LICENSE](LICENSE).
