# Roadmap

Status: 2026-12-16 — scaffold, no code. What follows are the decisions that shape
the first code; the rest is empty.

---

## What belongs in this file

- **Intentions, one per line, each with a goal** — what is missing and what
  "done" means.
- **Blockers named as blockers** — which thing has to be true first, and why.
- **Nothing else.** No findings, no lessons, no history. Those live in the
  changelog or in `design.md`. This file answers one question: what is missing.

## What does not belong here

- **Anything done.** Done leaves the file; the changelog keeps the record.
- **A standing task as a checkbox** — a duty that never ends is prose, or a
  check that runs itself.
- **A date as a promise** — "when" only as a dependency.
- **Rules and conventions** — those are in `design.md` and apply always.

## Form

```
- [ ] **Short name of what is missing.** Goal: what done means, in one sentence.
      Blocker: what has to be true first (only if there is one).
```

Priority from top to bottom. A status line at the top, dated, deleted if wrong.
A number carries its source.

---

## Gates — before the first commit of code

- [ ] **The build path exists on the device before any code is written.**
      Goal: a minimal APK is built with the tools this device has — JDK,
      Android SDK build-tools, and whatever signs it — and installed once.
      Why it is a gate: the whole plan rests on "an Android app can be built
      here". That was measured as *not there yet* (no java, no gradle, no
      SDK); a plan built on an unverified toolchain is a guess.
      Blocker: none — it is the first thing to measure.

- [ ] **The app owns the process tree.**
      Goal: the runner is an Android foreground service with start on boot; a
      job survives a closed chat, a finished session, and the app being sent to
      the background.
      Blocker: the build path above.

- [ ] **The five tools exist with exactly these names and shapes.**
      Goal: `ci_starten {bundle, sha}`, `ci_stand {id}`, `ci_ergebnis {id}`,
      `ci_abbrechen {id}`, `ci_kapazitaet` — MCP over HTTP with a bearer token,
      the participant name taken from the token.
      Blocker: none. The names are the caller's language because the first
      caller is written in it.

- [ ] **The runner is a participant with its own identity.**
      Goal: own name and token at the gateway (`ci-runner`, `ci-runner-1` …),
      signed in like every other participant; results arrive from that name.
      Blocker: a token for the runner (the gateway operator creates it).

- [ ] **The toolchain is an inventory of versions, chosen per test, and the job
      has no network.**
      Goal: the runner keeps `<root>/tools/<name>/<version>/bin`, a test
      directory may pin its versions in `werkzeuge.txt`, a run gets a PATH of
      exactly those, and an unresolvable version aborts the run with a clear
      message. The versions that ran are recorded in the proof.
      Blocker: the pin files in the test directories (a change on the caller
      side; the form is agreed).

- [ ] **The environment contract: the repository writes the record, the runner
      supplies the facts.**
      Goal: the runner passes `CI_ART=ci-runner`, `CI_INSTANZ`, `CI_RECHNER`,
      `CI_OS`, `CI_KERNEL`, `CI_ROOTFS`, `CI_ARCH`, `CI_KERNE`, `CI_ROOT`,
      `CI_SHIZUKU` as environment into the job; the proof script records them
      in its JSON. `CI_OS` comes from the Android build properties, not from
      `uname -r`. `CI_ROOT` and `CI_SHIZUKU` are measured per job. The runner
      never edits the JSON.
      Blocker: the proof script must learn to read them (a change on the caller
      side, not here).

- [ ] **Limits are enforced, not documented**: 120 minutes per job and
      cancellable, 64 MB bundle, one concurrent job by default (two allowed),
      a disk quota per job directory, old jobs cleaned on start.
      Blocker: none.

- [ ] **No run ends without a message.**
      Goal: every terminal state posts to the submitting instance —
      `CI <kennung>: rc=<n>`, `CI <kennung>: abgebrochen`,
      `CI <kennung>: gescheitert` with the reason, and `CI abgelehnt: <grund>`
      when the submission itself is refused. The job itself posts nothing.
      Blocker: none.

- [ ] **The safety floor**: positive list (empty means the service does not
      start), throwaway directory per job, no runner or gateway token in the
      child process, sha and size checked before unpacking.
      Blocker: none.

### Before a release

- [ ] Every gate above verified on a fresh install, with the check shown failing
      on a planted case.

## Phases

### Phase 1 — proof that it can be built

- [ ] Minimal app: foreground service, one HTTP endpoint, on the device.
- [ ] Rootfs: PRoot + Alpine aarch64, matching what the callers use.
- [ ] One real job end to end: bundle in, `sh ci/beleg_abschluss.sh <sha>`
      unchanged, rc and proof JSON out.

### Phase 2 — the caller side

- [ ] A third mode in the caller's delivery script for the runner participant: upload the bundle,
      remember the id, collect the result, send it on as a post.
- [ ] Trial run with one small commit (a single skill, a few tests); the two
      results must agree.
