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

**So a job does not arrive as post.** It arrives as a **file** addressed to
the runner (see "The bundle does not travel inside a message" below for the
transport): the caller uploads a one-line order file under the fixed chain
name `ci-auftrag` for `ci-runner`, and the runner polls the gateway for it
(`GET /gross?name=ci-auftrag&meta=1`, allowed for a send-only participant),
looking for a number it has not processed yet. A poll takes the metadata
(`nr`, name, sender, size, sha256); only a new `nr` from a sender on the
positive list triggers a download and the order is parsed from the file.

The five operations keep their names because the first caller is written in
that language:

| Operation | Input | Answer |
|---|---|---|
| `ci_starten` | bundle file reference, `sha`, optional `voll` (default `false`) | `id`, `zustand` |
| `ci_stand` | `id` | `zustand`, `schritt`, `sekunden`, `letzte_zeile` |
| `ci_ergebnis` | `id` | `rc`, `dauer`, `beleg` (JSON object), `protokoll_ende` |
| `ci_abbrechen` | `id` | `zustand` |
| `ci_kapazitaet` | — | `kerne`, `ram_frei`, `laufend`, `grenze` |

Requests arrive through the `ci-auftrag` file; the runner answers by post
under its own name (completion states are fixed in §4a). A sender that is not
on the positive list is ignored — the sender's identity comes from the
metadata the gateway gives for the file.

### Message format

Agreed with the first caller on 17.12.

**One message is one line of `key=value` tokens**, separated by whitespace.
The first token is the operation. Unknown operation, unknown field, missing
required field or a value that does not parse: the job is **not** started and
the answer is `CI abgelehnt: <grund>` (no id exists). Field order is free.

| Request | Line |
|---|---|
| start | `ci_starten kennung=<k> sha=<40hex> datei=<name> nr=<nr> groesse=<bytes> sha256=<64hex> [voll=ja]` |
| status | `ci_stand kennung=<k>` |
| cancel | `ci_abbrechen kennung=<k>` |
| capacity | `ci_kapazitaet` |

- The line lives in a file uploaded under the chain name `ci-auftrag` for
  `ci-runner`. There is no subject: `kennung` is a token like any other
  (`kennung=<k>`), chosen by the sender (`<sha7>` or `<sha7>-2` for a second
  run). It must not belong to a job that is still held; a duplicate is
  refused.
- `voll=ja` asks for a full run (`BELEG_VOLL=1`); absent or `voll=nein` means
  no.
- `datei`, `nr`, `groesse`, `sha256` describe the uploaded bundle (see below).
  The runner fetches by `nr`, requires the fetched file's name to equal
  `datei`, and checks size and sha256 before unpacking.

**Answers** (from `ci-runner` to the sender, by post, one line of
`key=value`):

- terminal state — subject `CI <kennung>: rc=<n>` / `CI <kennung>: abgebrochen`
  / `CI <kennung>: gescheitert: <grund>`, line
  `rc=<n> dauer=<sek> kennung=<k> [beleg=<kette> nr=<nr> groesse=<bytes> sha256=<hex>]`.
  The four proof fields refer to the proof file, not to the bundle: the proof
  JSON (6–8 KB) is uploaded through the gateway's file path under the name
  `<kennung>-beleg.json` and only its reference is named. Without a proof
  (failed to run) the `beleg=…` part is absent.
- `ci_stand kennung=<k>` →
  `ci_stand kennung=<k> zustand=<…> schritt=<…> sekunden=<n> letzte_zeile=<text>`.
  `letzte_zeile` is the **last** field: its value is the rest of the line,
  newlines replaced by spaces, capped at 200 characters.
- `ci_abbrechen kennung=<k>` → `ci_abbrechen kennung=<k> zustand=<…>`.
- `ci_kapazitaet` → `ci_kapazitaet kerne=<n> ram_frei=<n> laufend=<n> grenze=<n>`.

Numbers are decimal without separators; seconds are whole seconds.

**A polled order is marked seen only when the job is on disk.** A crash
between reading the file and recording the job must leave the order
unprocessed, not lost: the last processed `nr` is written after the job record,
never before.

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

### Pinned tools, chosen per test

Tools are not pinned once for the whole run. The runner keeps a versioned
inventory on disk — `<root>/tools/<name>/<version>/bin/…` — and each test
directory may carry a file `werkzeuge.txt` in the same format as the
repository's pin file (`name==version` per line).

For a run the runner builds a `PATH` from exactly those versions and hands it
to the child process.

- No `werkzeuge.txt` in a test directory: the repository's global pin applies.
- A version named there that is not in the inventory: **the run aborts with a
  clear message**. It never falls back to another version that happens to be
  installed — that is how a run turns green against the wrong toolchain.
- The versions that actually ran are written into the proof, per tool name.
  Without them "green" is not reproducible a week later.

A job has no network, so the inventory changes only when the runner is set up
or updated — and the callers are told when it does.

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
| Wall clock per job | 120 minutes by default, configurable, cancellable | a hung job must not hold the device overnight |
| Bundle size | 64 MiB per file | the gateway's file path caps a file at 64 MiB; measured job bundles run 8–17 MB. A bigger bundle is refused with 413 by the gateway and named as the reason by the runner |
| Concurrent jobs | 1 by default; 2 allowed | 4 cores: measured, one comfortable, two tight |
| Disk | job directory under a bounded quota; old jobs cleaned on start | a leak of 100 MB job trees fills a phone over weeks |

A job over its limit is stopped with a named reason; it is not silently killed.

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
| Timeout | Cancelled, rc recorded as timeout, directory cleaned |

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
