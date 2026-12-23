# Design

The contract between a caller and the runner, the lifecycle of a job, and the
limits that keep one bad job from taking the device with it.

Undecided things are named at the end. A design document that silently decides
by omitting is worse than one that admits the hole.

---

## 1. The one thing this must be

**The app owns the process tree — not a chat turn.**

Everything else follows from that. A job is not started by an agent session, so
it cannot be killed by a session ending, a handover, or the app being sent to
the background. It is started by an Android foreground service with start on
boot, and a job that was running when something killed the process is either
resumed from a checkpoint or reported as interrupted — never silently gone.

That distinction is the whole product. A runner that dies with the thing that
started it adds nothing.

## 2. Interface

**The runner is a send-only participant at the message gateway.** It has a
participant name (on the first device `ci-runner`, more runners `ci-runner-1`,
`ci-runner-2` …) and its own token; the name is derived from the token at the
gateway and never taken from a payload. There is no `fremd` label: the
identity of a runner is its participant name.

**It has no LLM and no doorbell** (user decision, 17.12.). A script sends what
the runner has to say; anything the gateway sends it would have to wake
something that does not exist. The gateway therefore registers it on the
send-only line (`ci-runner <sha256> senden`): it may post
(`briefkasten_senden`) and upload or fetch its own files through `/gross`,
and may **not** `klingel_wach`, read post, or be the recipient of a message —
a post addressed to it is refused, and a broadcast does not list it as a
recipient.

**How a job arrives (user decision, 17.12., 15:31).** No polling: the app
serves MCP over HTTP on **port 8916** and the callers speak the tools over it.

- Endpoint: `http://<runner>:8916/` — JSON-RPC 2.0 (`initialize`, `ping`,
  `tools/list`, `tools/call`), answers `application/json`.
- Auth: `Authorization: Bearer <participant token>`. The runner keeps a copy
  of the gateway's participant list (names and sha256 hashes only) and takes
  the caller's name from the token; send-only participants cannot call.
- The bundle still travels through the gateway's file path (§ below): the
  caller uploads it for `ci-runner`, then passes its `/gross` number `nr` to
  `ci_starten`. The runner fetches it with its own token.
- Every participant of the gateway may use the runner (no separate list).

| Tool | Input | Answer |
|---|---|---|
| `ci_starten` | `sha` (40hex), `nr`, optional `kennung`, `voll`, `seit`, `repo`, `datei`/`groesse`/`sha256`, `arbeits_token_age` | `kennung`, `zustand` (`genommen`/`wartet`), `platz` |
| `ci_stand` | `kennung` | `zustand`, `schritt`, `sekunden`, `letzte_zeile`, `platz` |
| `ci_ergebnis` | `kennung` | `zustand`, `rc`, `dauer`, `beleg` (JSON object), `protokoll` (full logs as `log.tgz`: `datei`, `nr`, `groesse`, `sha256`), `protokoll_ende` |
| `ci_abbrechen` | `kennung` | `zustand` |
| `ci_kapazitaet` | — | `kerne`, `ram_frei`, `laufend`, `grenze`, `warteschlange`, `parallel_moeglich`, `grund` |
| `ci_frage` | `frage`, optional `kennung` | `antwort` (from stored state and log; no LLM) |

- `kennung` defaults to `sha[0:7]`; it must not belong to a held job.
- `seit` (40hex) becomes `BELEG_SEIT`; `voll` becomes `BELEG_VOLL=1`; `repo` names
  the persistent history of this repository (default `default`).
- A caller may have one job at a time. Another job waits in a FIFO queue
  (`zustand=wartet`, `platz`); `ci_kapazitaet` measures free RAM before it
  answers whether the next parallel job fits.
- Results are posted automatically to the caller under the runner's own
  (send-only) name — `CI <kennung>: rc=<n>` / `abgebrochen` /
  `gescheitert: <grund>` (§4a). `ci_stand`/`ci_ergebnis` are the fallback for
  a run that dies silently.

### Publishing/installing: the caller by default — the age working token additionally

Decision 18.12. (user): the runner runs the proof and posts its result line —
and by default it does **not** publish or install. **Publishing and installing
happen on the caller's side**: s25 fetches the proof file from the gateway's
file path (`gross.sh holen --nr <nr>`), checks sha256, reads
`sha`/`gueltig`/`grund` from the JSON and runs the install as a pre-step of its
doorbell before any LLM turn starts.

**In addition, the earlier path stays available** (user, 18.12./19.12.): if the
caller sends its participant token as an age ciphertext in
`arbeits_token_age` (X25519 recipient key of the runner; the private key is a
file on the runner, 0600), the runner decrypts it for that job only, builds a
temporary `BRIEFKASTEN_KONFIG` (token file 0600, `BRIEFKASTEN_URLS`,
`MINIS_INSTANZ=<caller>`) and `SKILLABGLEICH_SKILLS` in the job directory and
passes `RUNNER_EINSPIELEN=ja` to the proof script — then the proof's own
install step runs as before. The token files are deleted after the job and the
token never reaches a log. Without `arbeits_token_age` there is no decryption
and no install in the runner.

- The proof file is uploaded for every finished run — including `rc != 0` and
  an invalid proof: its `grund` and `stufen_von` are what the caller needs.
- **The full logs travel as an archive (23.12.2026).** `protokoll_ende` (the
  last five lines) is not enough: a proof run writes several logs with
  thousands of lines — `log.txt` (job output) and the proof's output files
  (`work/*ausgabe*`). At the end of every job the runner packs them into
  `log.tgz` (gzip + ustar tar), uploads it through the gateway's file path as
  `<kennung>-log.tgz` and names it in the result line
  (`log=<name> nr=<nr> groesse=<bytes> sha256=<hex>`); `ci_ergebnis` returns
  the same under `protokoll` and uploads it on demand for a job that ended
  before this version. The caller fetches it with
  `gross.sh holen --nr <nr>` and checks sha256. Contents: `log.txt` and every
  top-level file in `work/` whose name contains `ausgabe` or ends with
  `.log` — not the checkout, not the bundle, not the proof JSON. A failed
  upload does not invalidate the run; the result line says `log=NICHT_HOCHGELADEN(...)`.

### The old order channel (kept until the callers switch)

Before the MCP tools existed, the job arrived as a one-line order file under
the chain name `ci-auftrag` that the runner polled (`GET
/gross?name=ci-auftrag&meta=1`, a new `nr` from a sender on the positive
list). The line is `key=value` tokens, operation first:
`ci_starten kennung=<k> sha=<40hex> datei=<name> nr=<nr> groesse=<bytes>
sha256=<64hex> [voll=ja] [seit=<40hex>]`; `ci_stand`, `ci_abbrechen`,
`ci_kapazitaet` travel the same way. Unknown fields refuse the order. The
runner keeps this path until the first caller has switched to the tools.

### The bundle does not travel inside a message

A message is limited to 6000 characters and the attachment path to 45 KB
base64, while measured job bundles run 8–17 MB. The bundle therefore goes
through the gateway's **file path** (`/gross`, same gateway, same participant
token, HTTP body, up to 64 MiB):

- the sender uploads the bundle for the runner as recipient under any chain
  name (`gross.sh senden <bundle> ci-runner --name <kette> --keine-nachricht`
  — the automatic file notice is meaningless for a send-only participant; the
  order file is the single job message: one job, one message);
- the gateway keeps the bytes as they are, never unpacks;
- the runner fetches the file by number with its own token, verifies size and
  sha256 and unpacks it itself;
- the file path is reachable only for sender and recipient (403 for anyone
  else, 401 without a token), only over the tunnel (Tailscale/WireGuard; LAN
  sources get 403), and the gateway removes old files after a TTL (default
  7 days).

The file reference (name, number, size, sha256) travels in the `ci_starten`
line of the order file. A bundle that is missing, larger than the limit, or
whose sha256 does not match is refused before anything is unpacked.

Execution is fixed and has no parameters beyond the commit: unpack the bundle,
check out `sha`, run `sh ci/beleg_abschluss.sh <sha>` **unchanged**. Whether to
run everything or only what changed is decided inside the script from its own
proof cache — a caller parameter would be a second opinion about selection.

`voll=ja` asks for a full run; the runner translates it into the environment
variable the script already reads (`BELEG_VOLL=1`). The flag is not written into
the commit — a run flag stored in the repository would make the same commit mean
two different things.

## 3. Job lifecycle

| State | Means | Leaves when |
|---|---|---|
| `genommen` | Bundle arrived, size and sha checked | unpacking starts |
| `laeuft` | The script runs in the throwaway directory | it exits, timeout, or cancel |
| `fertig` | Result stored: rc, duration, proof JSON, log tail | collected, then expired |
| `abgebrochen` | Cancel asked and the process is gone | result is collected or expired |
| `gescheitert` | Could not start: bad bundle, unknown sha, no space | — |

Steps in order, each one recorded so `ci_stand` can name the current one:
receive → verify → unpack → checkout → run → collect → clean.

The result is kept after the job for a bounded time so a caller that was offline
can still collect it; after that the job directory is removed.

## 4. Environment contract

The proof JSON is written by the thing that measured, not by the runner
afterwards — a report about itself from the reporter is worth nothing.

So the runner passes its facts as environment variables into the child process
and the repository's proof script records them:

| Variable | Value |
|---|---|
| `CI_ART` | `ci-runner` — the kind of execution the proof was produced under. There is no `fremd`: the identity of who ran it is the participant name |
| `CI_INSTANZ` | the runner's participant name at the gateway (`ci-runner`; with several runners `ci-runner-1`, `-2`) |
| `CI_RECHNER` | the host the runner runs on, from its own configuration |
| `CI_OS_FASSUNG` | the system release, measured — from the Android build properties (`ro.build.version.release` / SDK), **not** from `uname -r`: a kernel branch name such as `android15-8` is not the system version |
| `CI_KERNEL` | kernel release string |
| `CI_ROOTFS` | userland version (PRoot + Alpine, with the Alpine release) |
| `CI_ARCH` | `aarch64` |
| `CI_KERNE` | core count |
| `CI_ROOT` | `ja` / `nein` — whether root actually was available inside this job |
| `CI_SHIZUKU` | `ja` / `nein` — whether the Shizuku call path actually worked inside this job |
| `CI_WERKZEUGE` | JSON object, tool name → version, the versions that actually ran |

The repository reads exactly these names and writes them as `umgebung`
`{art, instanz, rechner, os_fassung, kernel, rootfs, arch, kerne, root, shizuku,
werkzeuge}`; `kerne` is an integer, `root`/`shizuku` accept `ja`/`nein` or
`true`/`false`, `werkzeuge` is a JSON object. A missing value becomes `null`,
never a default.

**Wire.** The message gateway is the only wire. The runner is a **send-only
participant**: it polls the order file through the gateway's file path and
answers by post with its own token. No second protocol, no separate port, no
doorbell: the gateway's authentication, its name-from-token rule and its
refusal of post to a send-only participant apply to the runner exactly as to
every other participant.

The runner is a **normal participant** at the message gateway, not an anonymous
service: it has its own name and token, and its results arrive from that name.
That makes the origin of a proof a fact the gateway enforces rather than a
sentence in a document. There is no `fremd` identity anywhere — not in the
gateway, not in the proof, not in `CI_ART`.

`CI_ROOT` and `CI_SHIZUKU` are measured per job, not announced by the runner:
a device test that ran without the privilege it assumed must not look like one
that had it. The proof script writes them into `umgebung` as measured values;
a variable that is missing is recorded as `null`, never as a default.

Without that field a reader cannot tell a device proof from a runner proof.
Device tests must not be skipped silently on the runner while the proof stays
green — they are meant to run here, because the runner is a real device with
root and Shizuku.

**The place of a run does not change what it proves.** The chain is: one
commit in a bundle, the tests on that commit, a proof carrying the commit and
the environment. If commit and tests are the same, the location adds nothing to
the content — a green proof from the runner is as good for publishing and for
installing as one from the requester.

`umgebung` is therefore mandatory as a **record of origin**, not as a veto: it
lets a reader place a red result (a test window can fail on a different kernel
without anything being wrong) and distrust an odd green one. Tests that concern
one specific device — its own doorbell, its own routes — are not part of the
content proof at all; they are a check after installing, and they belong to the
device that installs.

### Tools: declared by each test, fetching in its bootstrap

**The base sandbox is minimal on purpose.** It has the userland and nothing a
test did not ask for — a general pre-installed inventory would never match the
versions the tests need. A tool that a test lacks is not a sandbox gap: every
test determines its own dependencies, names its source and its version, and
fetches them in its bootstrap.

- **Standard lint tools are always there, at their latest version**: ruff,
  shellcheck, ty, pwsh (and actionlint) — they are mandatory in every test.
  The runner's own base also carries what its engine needs: python3, a shell,
  age (working-token decryption), git (clone), bash, curl. These are not
  pinned per test.
- A test directory declares additional tools in `werkzeuge.txt`
  (`name==version` per line; where a version does not come from the standard
  package source, the declaration names the source too). The declared
  versions come from the versioned store and take precedence in the `PATH`
  for that run.
- Before the test runs, its bootstrap resolves every declared version from
  the named source, fetches exactly that version, verifies it and puts it
  under the job's tools directory; the `PATH` is built from those versions
  only.
- A declared version that cannot be resolved or fetched: **the run aborts
  with a named reason**. It never falls back to a different version that
  happens to be installed — that is how a run turns green against the wrong
  toolchain.
- The versions that actually ran are reported in the proof, per tool name
  (`CI_WERKZEUGE`). Without them, "green" is not reproducible a week later.
- Dependencies are per test, so two tests of the same run may legitimately
  need different versions of the same tool.
- Fetched versions are cached by content on the runner (across jobs) so a
  later job does not download them again; the `PATH` composition stays per
  test.

## 4a. Completion action

**No run ends without a message.** Every terminal state posts through the same
message gateway the callers use, with the runner's own token, to the instance
that submitted the job:

| Terminal state | Subject | Text |
|---|---|---|
| finished | `CI <kennung>: rc=<n>` | result summary; the proof JSON travels with it (it is small) or is fetched through the file path |
| cancelled (by request or timeout) | `CI <kennung>: abgebrochen` | which of the two, and how long it ran |
| failed to run | `CI <kennung>: gescheitert` | **the reason**: which check, which value |
| refused at submit | `CI abgelehnt: <grund>` | no id exists yet — this is the only proof the message was received |

- `<kennung>` is the job id. The refused case has none, so the subject carries
  the reason and nothing else: without it the caller sees a failing call and
  cannot tell whether anything arrived at all.
- `gescheitert` must name the check and the value that failed — "something went
  wrong" tells the caller nothing they can act on.
- The job itself posts nothing. Intermediate progress is visible through
  `ci_stand`; a message per step would wake a model at every step, and that is
  exactly what this is meant to avoid.
- The post is the final step and is retried on failure — a held message is
  better than a silent one.

That rule exists because of a measured loss: three runs died silently in one
night, and nobody learned it from the runner.

## 5. Limits

| Limit | Value | Why |
|---|---|---|
| No wall clock, no inactivity kill | none — a quiet stretch is **observed**, not judged | a long run must not be killed for being long, and a run that waits (network, lock, sleep) for minutes is still alive; killing it on "no CPU/log activity" would be a false positive |
| Bundle size | 64 MiB per file | the gateway's file path caps a file at 64 MiB; measured job bundles run 8–17 MB. A bigger bundle is refused with 413 by the gateway and named as the reason by the runner |
| Concurrent jobs | 1 by default; 2 allowed | 4 cores: measured, one comfortable, two tight |
| Disk | job directory under a bounded quota; old jobs cleaned on start | a leak of 100 MB job trees fills a phone over weeks |

A job over a limit is stopped with a named reason; it is not silently killed.

## 5a. History per repository

A proof expires (7 days) and the mutation cache is what makes a short run
possible; both live in the **history of the repository** and outlive a single
job. Every job gets a fresh checkout and fresh `/tmp`, but the caller's shared
directory view and the proof cache are mapped to a persistent per-repo store
on the runner (configuration: history directory; the job names its `repo`):

- proofs: `history/<repo>/belege/<sha>.json` — copied into the job's proof
  directory before the run (the caller's script derives its selection from
  the valid predecessor proofs there) and the new proof is copied back after;
- mutation cache: the checkout's `beleg-cache` is a link into
  `history/<repo>/beleg-cache`, so cached mutation results carry over from
  job to job;
- nothing else from a job survives: the clone is thrown away.

Without that history `seit` would mean nothing and every run would be the
first full run.

## 6. Security

- **Positive list.** Only named participants may submit a job; the name comes
  from the token the gateway verified, never from the message text. The list
  lives in configuration — not in code — so another participant can be added
  without shipping a new build. An empty list means the runner accepts no job.
- **Bundles come through the gateway's file path.** The gateway accepts the
  upload only from the token owner, lets only sender and recipient fetch the
  file, requires the tunnel (LAN sources get 403), and removes old files after
  a TTL (default 7 days). The runner downloads with its own token, checks size
  and sha256, and deletes its copy after the job.
- **A throwaway directory, never a shared one.** The bundle is unpacked into a
  fresh directory per job; nothing from a job is written where a caller could
  read it later, and nothing from the device is mounted read-write into it.
- **No network token in the child.** The job process does not inherit the
  runner's token or the gateway's credentials — leak into a test log is the
  failure this prevents.
- **Size and sha checked before unpack.** A bundle that fails either is refused
  before anything runs.

## 7. Failure model

| What happens | What the runner does |
|---|---|
| The app is killed during a job | The service is restarted; the job is reported `gescheitert` with the reason unless it was resumed from a checkpoint |
| The caller disappears | The job finishes; the result stays until collected or expired |
| The bundle is corrupt or the sha is unknown | Refused before unpacking, with the reason |
| Disk full | Job refused at receive; current job stopped with a named reason |
| Two jobs at once | Second waits for a slot, or is refused if the queue is full — never both at once |
| Quiet stretch (no CPU time, no log growth) | Not a failure. `ci_stand` adds a `beobachtung`: process count, state letter, wait channel, open sockets (e.g. SYN_SENT), CPU seconds, seconds without progress, and a plain sentence — observation only, no verdict |

## 8. Deliberately undecided

- **Rootfs layout on the device** — where the PRoot rootfs lives and who owns
  it. Configuration value, decided when the installer exists.
- **How the service is kept alive** (boot receiver + foreground service type,
  or an init hook) — whichever is reliable on the target device; measured, not
  assumed.
- **Checkpointed resume** — whether a job survives an app kill, or is simply
  reported as interrupted. Start with "reported"; resume only if the measured
  loss justifies the complexity.
- **Token lifetime** — format and rotation are the gateway operator's
  (`ci-runner` has a participant token like any other participant). Where the
  token lives on the runner device is configuration.

## Tool store and test dependencies (23.12.2026)

The versioned tool store under `/job/tools/<name>/<version>/bin` is filled from
what the tests declare (`werkzeuge.txt`) and the global pins, and `job.sh`
prepends what exists to PATH. A declared version that is missing is **not** an
abort any more: the runner cannot keep every tool in every version, and the
test runtime of the caller (woa-l: `ci/testwerkzeuge.py`) ensures its own
dependencies — PATH, then the store, then apk/pip — and fails by name when a
tool is still missing. `job.sh` prints one notice per missing tool.
