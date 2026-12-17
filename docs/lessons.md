# Lessons from the first caller

The runner's caller (woa-l) has solved a number of CI and proof problems the
hard way. This file collects what applies to the runner — so the runner
does not solve the same problem a second time. Source: woa-l's `docs/DESIGN.md`,
`docs/ROADMAP.md` and `CHANGELOG.md` (German original; this is the distilled
list). Each entry names what the caller found and what the runner does with it.

## Why a runner at all — and where it sits

- **The local run is the pre-check before commit and push; GitHub Actions
  runs again afterwards.** For the caller, the order is: local proof in the
  sandbox (green tests, red mutation counter-proofs) -> commit -> push ->
  GitHub Actions. A crash of the local run must not take OpenMinis down with
  it, so the runner is a **separate app in its own sandbox, decoupled from
  OpenMinis**: when it crashes, OpenMinis keeps running. GitHub is therefore
  NOT the pre-check — the runner is.
- **The runner is autonomous: a script works its payloads, no LLM.** It needs
  no doorbell, no pause, no watchdog and nobody reading or answering anything.

## What is a proof, and who decides

- **The device proof is the authority**, and it records `umgebung` as the
  origin of the result — never edited by the runner.
- **Unknown is not green.** A status that cannot be determined (offline, no
  run for this sha, run still open) is not success. The runner's states say
  `unbekannt` rather than assuming a green result; a result belongs to the
  exact sha it names.
- **A result counts only from a clean worktree at that exact commit.** The
  runner checks out the sha from the bundle into a fresh directory, so that
  condition is by construction.
- **A proof expires (default 7 days)** — older is `VERALTET`, i.e. red. A
  predecessor proof carries the selection (`seit`) for the next run. The
  runner therefore keeps a **persistent history per project/repo** (proofs
  and the mutation cache) across jobs — without it no cache can build up, no
  short run can happen and `seit` would mean nothing.
- **A partial proof is only allowed for skill-local changes** (`skills/<name>/…`);
  a shared file (`ci/`, `tools/`, `installer/`) forces a full run. The runner
  does not decide this — the proof script is the judge, and the runner reports
  it unchanged.
- **A proof that ran nothing and fetched nothing is not a green proof.** The
  runner never invents a result; if the script gave none, the job is
  `gescheitert` with the reason.
- **A mutant that is red for the wrong reason proves nothing** (an
  `ImportError` counted as "covered"). The caller guards with a control run
  and with `FAILED`/`AssertionError` as the only accepted witness. The runner
  does not judge this; it only carries the proof.
- **The tool is proved, not counted with the measurement.** A separate short
  *tool proof* (minutes) is a precondition for the long mutation proof
  (hours). On a fresh runner userland the first job therefore legitimately
  has to run the tool proof first.

## Running the tests on a device

- **The test stage runs parallel (3 directories at once); the mutation stage
  must not.** Three at once cut the stage from 19.5 min to 8 min; but under
  load the sandbox can die with `ENOSYS`, and individual tests with a 30 s
  budget time out. `CI_TEST_PARALLEL=1` is the documented way back — the
  runner sets it.
- **Concurrent mutants would kill each other**: the doorbell test suite ends
  *every* process under `/tmp/ciklingel.*` when it starts. The runner runs one
  job at a time (`max_parallel` 1) and lets `ci_kapazitaet` say why.
- **No test may hang on machine state.** Environment, timezone, clock and
  paths are set, not inherited. In the runner: `TMPDIR` is the guest's `/tmp`;
  the guest's shared directory is a per-job directory; `BELEG_SEIT` and the
  other proof variables are not exported into the tests' environment.
- **Probes run one per process.** The full probe set in a single process ran
  into the app's map limit; the proof script already calls each probe in its
  own process. The runner does not group them differently.
- **A run per commit, not per branch**: a commit during a run invalidates the
  proof (up to an hour). The runner takes a `sha`, and the order names the
  commit, never a branch.
- **No wall-clock deadline, and no automatic inactivity kill.** A run that
  needs 121 minutes must not be killed at 120 — and a run that shows no CPU or
  log progress for a few minutes is often simply waiting (network, lock,
  sleep). The runner does not judge a quiet stretch: `ci_stand` reports an
  observation (process state, wait channel, open sockets, CPU seconds,
  seconds without progress) and the caller decides.
- **Liveness means PID *and* CPU time.** A hung process looks alive; a
  watchdog that only checks a PID reports a dead run as healthy and a healthy
  run as dead. The runner keeps the job state on disk with step and timestamp,
  measures progress by CPU time and log growth, and kills the whole process
  tree on abort.
- **Cancelled is its own outcome**, not red and not green. The runner has
  `abgebrochen`.
- **Every failure names its reason** — which check, which value. The runner's
  `CI abgelehnt: <grund>` and `CI <kennung>: gescheitert: <grund>` carry it.

## Tools and versions

- **Standard lint tools are always present at their latest version** — ruff,
  shellcheck, ty, pwsh, actionlint — and the runner's own base carries what
  its engine needs (python3, shell, age for the working-token decryption,
  git for the clone, bash, curl). Everything else a test needs it declares
  itself: `werkzeuge.txt` (`name==version`) names the version (and the
  source), and the runner takes exactly that version from the versioned tool
  store for the run (`PATH` precedence over the base). The versions that ran
  go into the proof (`CI_WERKZEUGE`).
- **Two findings about versions in the userland** (17.12.):
  * `age-keygen` from Alpine's age 1.4.0 produces a post-quantum hybrid pair
    by default; the caller expects the classic X25519 `age1…` pair — the
    classic pair comes from `age-keygen -pq=false` (the declared age version).
  * `curl` must be there because the briefkasten tests call it; it belongs in
    that test's own dependency declaration.
- **Privileged commands do not run inside PRoot** (`su` refuses: "Access
  denied"). The runner runs a host-side bridge outside PRoot: a command from
  the guest is executed by the app uid and the answer is read back — the
  guest-side `android-shizuku-cli` is a small client of that bridge.

## Not copied

- GitHub Actions budgeting (minutes are free for public repositories and
  count for private ones) belongs to the caller's GitHub workflow, not to the
  runner.
- The caller's doorbell, pause and watchdog machinery is device integration
  the runner does not need: no LLM runs here, nobody reads or answers, and
  the app works its payloads on its own, script-driven.
