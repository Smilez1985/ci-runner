# Changelog

Notable changes, per release, newest first. Written for whoever needs to know
what is different.

## Unreleased — scaffold

- **Stable signing key (user, 23.12.).** Every GitHub Actions build used a
  fresh Android debug key, so each new APK had a different signature and could
  not be installed over the existing app (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`).
  The repo now carries `signing/ci-runner.jks` (debug quality, not a secret);
  `app/build.gradle.kts` signs the debug build with it (alias `cirunner`).
  versionCode 2 / versionName 0.2.0. One-time: the previously installed APK
  (old, lost key) must be uninstalled once — back up `files/` first.

- **The tool store is a source, not a condition (user, 23.12.).** `job.sh`
  used to abort a job when a tool version named in a test folder's
  `werkzeuge.txt` (or a global pin) was missing from `/job/tools`. The runner
  cannot hold every tool in every version; the test itself now ensures what it
  needs (the caller's test runtime looks into the store, then apk/pip, and
  fails by name). `job.sh` prints a notice and continues with the tools it has.

- **Full logs as an archive in the result (user, 23.12.).** `ci_ergebnis` used
  to return only the last five lines (`protokoll_ende`) — useless when a
  proof run writes thousands of lines across several files. The runner now
  packs `log.txt` and the proof's `*ausgabe*` files into `log.tgz`, uploads it
  through the gateway's file path as `<kennung>-log.tgz` at the end of every
  job (also for `rc != 0` / `abgebrochen`) and names it in the result line
  (`log=… nr=… groesse=… sha256=…`); `ci_ergebnis` returns it under
  `protokoll` and uploads it on demand for older jobs. A failed upload names
  itself and does not invalidate the run. Design §2 updated.

- **The age working-token path is back, in addition to the caller's install
  (user, 18./19.12.).** Default stays: the caller fetches the proof and
  installs it. If the caller sends `arbeits_token_age`, the runner decrypts it
  for that job only (age key on the runner, 0600), builds its temporary
  `BRIEFKASTEN_KONFIG`/`SKILLABGLEICH_SKILLS` and sets `RUNNER_EINSPIELEN=ja`
  — the earlier behaviour. No token is sent, no decrypt; files are deleted
  after the job.

- **The runner publishes nothing (decision 18.12.).** The working-token path
  is gone: no age decryption in the job, no temporary `BRIEFKASTEN_KONFIG` /
  `SKILLABGLEICH_SKILLS`, no `RUNNER_EINSPIELEN`. `ci_starten` still accepts
  `arbeits_token_age` and ignores it. The caller (s25) fetches the proof file
  and runs the install as a pre-step of its doorbell. The proof file is
  uploaded for every finished run, also when `rc != 0` or the proof is invalid
  (`grund`/`stufen_von` are the point). Design §2 and the changelog updated.

- **First real run reached the end (woa9, 3fbec28): rc=0, but the proof was
  not valid** — while it ran, the tool base was being re-ordered (user
  correction: standard lint tools latest in the userland; age/git/bash/curl
  as engine dependencies). What the run exposed and what was fixed: git 2.47.3
  from the version store was only the binary — its `git-core` helpers
  (git-receive-pack/upload-pack/shell) are now in the store with a wrapper
  that resolves its own path; the wrapper uses `readlink -f` so it also works
  when called through `libexec/git-core/git`. The 13 `test_uuo_einhaengen`
  tests that failed with `git-receive-pack: not found` pass afterwards.

- **Versioned tool store and per-test PATH (17.12.).** Tools are not taken
  from the userland but from a versioned store (`<runtime>/tools/<name>/
  <version>/bin`), filled from the versions the tests declare in
  `werkzeuge.txt` (`name==version`) and from the global pins
  (`tools/pins.txt`: ruff 0.16.10, shellcheck 0.11.0, actionlint 1.7.12,
  ty 1.1.0; the declared test tools: age 1.2.1, bash 5.2.37, curl 8.14.1,
  git 2.47.3 — the versions the caller runs, from its Alpine 3.21 packages
  and PyPI wheels). The executor builds the PATH per run from exactly those
  version directories; a declared version that is missing aborts the run with
  `Werkzeug fehlt: <name>==<version>`.

- **Privileged exec: host-side su bridge (17.12.).** `su` is denied inside
  PRoot, so the guest's `android-shizuku-cli` shim does not run su itself:
  it writes the command to `<jobdir>/su.req`, the job script's host-side
  loop (app uid, outside PRoot) runs `su -c` and writes `su.out`/`su.err`/
  `su.rc`, the shim prints the JSON the scripts expect. Measured: a guest
  command returned `uid=0(root)`. The app is authorized in Shizuku
  (participant entry in its package list) and has the superuser policy.
  Test side for the runner: `CI_TEST_PARALLEL=1`; `age-keygen` is wrapped to
  produce the classic X25519 pair (Alpine's age 1.4.0 defaults to a
  post-quantum hybrid pair); `BELEG_DATEI`/`BELEG_LOGS` are not set (the
  runner mode uses its default path beside the checkout and the job script
  collects it from there).

- **MCP over HTTP replaces polling (user decision, 17.12.).** The app serves
  the tools on port 8916 (`initialize`, `ping`, `tools/list`, `tools/call`;
  Bearer auth against a copy of the gateway participant list, name from the
  token, send-only participants cannot call). Tools: `ci_starten` (`sha`,
  `nr`, optional `kennung`, `voll`, `seit`, `datei`/`groesse`/`sha256`,
  `arbeits_token_age`), `ci_stand`, `ci_ergebnis`, `ci_abbrechen`,
  `ci_kapazitaet`, `ci_frage`. One job per caller, FIFO queue for the rest,
  free RAM measured before answering `parallel_moeglich`.
- **Working token for the publish/install step:** the caller sends its
  participant token as an age ciphertext (X25519 recipient key of the runner)
  in `arbeits_token_age`; the executor decrypts it inside the userland only
  for that job, writes a temporary `BRIEFKASTEN_KONFIG` /`SKILLABGLEICH_SKILLS`
  and `RUNNER_EINSPIELEN=ja`, and deletes all of it after the job. Measured:
  the synthetic job saw `RUNNER_EINSPIELEN=ja`, the config, the URLs and a
  14-byte token file; afterwards the token occurs nowhere in the app data.
- The woa-l runner-mode environment names are passed: `BELEG_DATEI`,
  `BELEG_LOGS`, `BELEG_SEIT`, `BELEG_VOLL`, `RUNNER_EINSPIELEN`.

- **Tool inventory in the userland (17.12.):** ruff 0.16.10, shellcheck 0.11.0,
  actionlint 1.7.12, ty 1.5.0, git 2.56.1, python3 3.14.11, bash 5.3.9 — the
  versions the repository pins (ruff and shellcheck match its pin file; the
  shellcheck version is read from the line that carries a number, not the
  title line). `CI_WERKZEUGE` reports the measured versions; `voll=1` sets
  `BELEG_VOLL=1`; a corrupt bundle ends with `git clone gescheitert`, rc 2.

- **The executor runs a job end to end (17.12.).** A PRoot + Alpine aarch64
  userland (minirootfs 3.25, git/python3/bash) with the proot binary from the
  Termux package works **as the app uid** (no root, no Magisk prompt) — the
  probe ran `id` inside the guest and reported uid 0 by proot's -0. The
  executor script (`job.sh` in the runtime directory) clones the bundle into a
  throwaway checkout, checks out `<sha>`, runs `sh ci/beleg_abschluss.sh
  <sha>` inside the guest with `CI_ART`/`CI_INSTANZ`/… from the app and the
  measured `CI_ROOTFS`/`CI_ROOT`/`CI_SHIZUKU`/`CI_WERKZEUGE`, maps the guest's
  the caller's shared directory and `/tmp` to per-job directories, and
  collects the proof as `beleg.json`. First full round through the real gateway (order file →
  poll → bundle → executor → post): `CI test1: rc=0` with
  `beleg=test1-beleg.json nr=8 …`.
- **Finding for the caller side:** the earlier `ci/beleg_abschluss.sh` of the
  main repository wrote to an absolute path under the caller's shared
  directory and ended with `ci/beleg_einspielen.sh` (publishing and installing
  through the caller's skill tree and participant token). Neither exists in a runner
  userland, so the script needs a runner mode (or a proof-only path) before a
  real order of that repository can run here.

- **First code: the runner service exists (17.12.).** Android foreground
  service on boot (`RunnerService`, `BootReceiver`), config in the app's
  files dir (URLs, token, chain, positive list, executor, limit), poll of
  the `ci-auftrag` chain every 15 s, order-line parser (unknown fields
  refused), bundle download with size/sha256 check, job directory and state
  file, result post through `briefkasten_senden`, proof upload as
  `<kennung>-beleg.json`. Without a configured executor a job is answered
  `CI <kennung>: gescheitert: kein Executor konfiguriert`. First run on
  pi500: service polls over a WireGuard tunnel to the gateway with the
  send-only participant token — `/gross` answers 404 "keine solche Datei"
  (allowed, no order yet).

- **Send-only participant: no LLM, no doorbell (user decision, 17.12.).**
  The runner never receives post: the gateway registers it on the send-only
  line (`ci-runner <sha256> senden`), refuses `klingel_wach`, reading and any
  post addressed to it. Therefore the job no longer arrives as post: the
  caller uploads a one-line order file under the chain name `ci-auftrag` for
  `ci-runner`, the runner polls `GET /gross?name=ci-auftrag&meta=1` for a new
  `nr` from a sender on the positive list, downloads it by `nr`, verifies
  size and sha256, and parses the same key=value line (now with `kennung=` in
  the line — the earlier proposal became the format because a file has no
  subject). Answers (terminal state, `ci_stand`, `ci_abbrechen`,
  `ci_kapazitaet`) stay post from `ci-runner`. A polled order is marked seen
  only after the job record is on disk.

- **Message format agreed with the first caller (17.12., design.md §2).**
  One line of `key=value` tokens per message, operation first; unknown or
  missing fields are refused and nothing starts. Start:
  `ci_starten kennung=<k> sha=<40hex> datei=<name> nr=<nr> groesse=<bytes> sha256=<64hex> [voll=ja]`;
  the bundle is uploaded with `gross.sh senden … --keine-nachricht` (one job,
  one message). Terminal answers carry the proof as a file reference
  (`<kennung>-beleg.json`), never the JSON inside the message; `ci_stand`,
  `ci_abbrechen`, `ci_kapazitaet` answer their own line. Two small proposals
  to the caller: `kennung=` also in the line (subject and token must agree) and
  `voll=ja` as a regular key instead of a bare word.

- **No `fremd`: the runner is an ordinary gateway participant (user decision,
  17.12.).** It carries a participant name and its own token (`ci-runner`,
  `ci-runner-1` …), signs in with `klingel_wach`, gets jobs as post from the
  caller and sends results as post under that name. The MCP-over-HTTP listener
  (port 8916) and the five-tool JSON-RPC interface are gone from the design;
  the five operations remain as post. The origin of a proof is its participant
  name — `CI_ART` stays `ci-runner` as the kind of execution, never `fremd`.
- **The bundle takes the gateway's file path.** A message is too small (6000
  characters) and the attachment path too narrow (45 KB base64), while bundles
  run 8–17 MB. The bundle goes through `/gross` on the same gateway with the
  same participant token (HTTP body, up to 64 MiB, tunnel only, sender and
  recipient only, TTL 7 days); the runner fetches it by name/number, checks
  size and sha256, unpacks and deletes its copy. The updated limit row and the
  security section follow from that.

- **The build path is measured and it works without an Android SDK on any
  device.** A hosted GitHub Actions runner (`ubuntu-latest`, JDK 21, Gradle
  8.9, AGP 8.7.3) built the minimal project into `app-debug.apk` — 6,877 bytes,
  sha256 `87985480ec11…d3013f` — and kept it as an artifact (run 49684456182).
  Same pattern as the host app's own debug build on a fork branch: build on
  Actions, download the artifact, install it. No JDK, no SDK, no Kotlin
  compiler on the runner device itself.

- Repository starts: `README.md`, `LICENSE` (MIT), `docs/design.md`,
  `docs/roadmap.md`, this file. No code, nothing claimed to run.
- The design states the whole point in one sentence: the app owns the process
  tree, not a chat turn. From it follow a foreground service, five MCP tools
  (`ci_starten`, `ci_stand`, `ci_ergebnis`, `ci_abbrechen`, `ci_kapazitaet`),
  a job lifecycle, and a fixed command line: `sh ci/beleg_abschluss.sh <sha>`
  on an unpacked bundle, unchanged.
- Two decisions recorded because they were argued:
  the proof JSON is written by the repository that measured, not by the runner
  afterwards — the runner supplies `CI_ART`, `CI_KERNEL`, `CI_ROOTFS`,
  `CI_ARCH`, `CI_KERNE` as environment and never edits the JSON; and the
  toolchain is pinned inside the runner's userland because a job has no network.
- Corrected again by the first caller: the place of a run does not change what
  it proves. A green proof from the runner is as good for publishing and for
  installing as one from the requester — `umgebung` stays mandatory as a record
  of origin, not as a veto. Device-specific checks belong after installing, on
  the device that installs.
- Three corrections from the first caller, taken into the design: the runner is
  itself a device with root and Shizuku, so device tests are **not** skipped —
  the proof records `instanz`, `geraet` and measured `CI_ROOT` / `CI_SHIZUKU`;
  tools are pinned **per test directory** (`werkzeuge.txt`) against an inventory
  of versions, an unresolvable pin aborts instead of falling back, and the
  versions that ran go into the proof; and every run ends with a message —
  `CI <kennung>: rc=<n>` or `CI <kennung>: abgebrochen` — while the job itself
  posts nothing.
- Environment names fixed with the repository side: `CI_OS_FASSUNG` (not
  `CI_OS`) and `CI_WERKZEUGE` (JSON object name → version) added; the wire is
  named: MCP over HTTP, JSON-RPC `initialize` + `tools/call`, `Authorization:
  Bearer`, endpoint at the listener root.
- The runner is a participant with its own identity, not an anonymous "foreign"
  one: its own name and token at the gateway (`ci-runner`, `ci-runner-1` …),
  signed in like any other. The proof records `art: ci-runner`, `instanz`,
  `rechner`, and the system release taken from the Android build properties —
  a kernel branch name like `android15-8` is not an OS version.
- Every terminal state posts, including the two that used to vanish quietly:
  a run that could not start posts `CI <kennung>: gescheitert` **with the reason**,
  and a submission refused outright posts `CI abgelehnt: <grund>` with no id —
  otherwise a rejected call is indistinguishable from a message that never
  arrived.
- Interface refined after review with the first caller: `ci_starten` takes an
  optional `voll` (translates to the script's `BELEG_VOLL=1`, never stored in
  the commit); the 64 MB limit is on the unpacked bundle because base64 inflates
  the request by about a third; a missing environment value is recorded as
  `null`, never as a default; and a foreign proof permits publishing, not
  installing onto a device.
- The first gate is a measurement, not a task: a minimal APK must actually be
  built on the device before any code is written.
