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

- [ ] **The app owns the process tree.**
      Goal: the runner is an Android foreground service with start on boot; a
      job survives a closed chat, a finished session, and the app being sent to
      the background.
      Blocker: none (the build path is measured — see the changelog).

- [ ] **The five operations exist with exactly these names and shapes, as a
      one-line order file.**
      Goal: `ci_starten`, `ci_stand`, `ci_ergebnis`, `ci_abbrechen`,
      `ci_kapazitaet` — one line of `key=value` tokens, uploaded under
      `ci-auftrag` for the runner; unknown fields are refused; the runner
      polls the chain and answers by post.
      Blocker: none. The names are the caller's language because the first
      caller is written in it.

- [ ] **The runner is a send-only participant with its own identity.**
      Goal: own name and token at the gateway (`ci-runner`, `ci-runner-1` …),
      registered on the send-only line (`ci-runner <sha256> senden`): may post
      and use `/gross`, may not sign in a doorbell or be a recipient of post.
      No `fremd` label anywhere — not in the gateway, not in `CI_ART`.
      Blocker: gateway with the send-only line (measured: 0.2.0-beta.6).

- [ ] **The bundle travels through the gateway's file path, not a message.**
      Goal: sender uploads the bundle to the gateway for the runner
      (`/gross`, same participant token, up to 64 MiB, tunnel only, TTL); the
      runner fetches it by name/number with its own token, verifies size and
      sha256, and deletes its copy after the job. A missing, oversized or
      mismatching bundle is refused before unpacking.
      Blocker: gateway with the file path (measured: `briefkasten` 0.3.6,
      gateway 0.2.0-beta.4).

- [ ] **The toolchain is an inventory of versions, chosen per test, and the job
      has no network.**
      Goal: the runner keeps `<root>/tools/<name>/<version>/bin`, a test
      directory may pin its versions in `werkzeuge.txt` (`name==version`, binary
      names), a run gets a PATH of exactly those, and an unresolvable version
      aborts the run with a clear message. The versions that ran are recorded in
      the proof. Initial inventory: ruff, shellcheck, ty, actionlint, bash, git,
      python3, tzdata, age (age and age-keygen).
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

- [ ] **Limits are enforced, not documented**: a stall guard instead of a
      wall-clock deadline (no CPU time and no log growth for 30 minutes),
      cancellable, 64 MiB bundle, one concurrent job by default (two allowed),
      a disk quota per job directory, old jobs cleaned on start.
      Blocker: none.

- [ ] **History per repository.** Goal: proofs and the mutation cache of a
      repository persist across jobs on the runner (`history/<repo>/belege`,
      `history/<repo>/beleg-cache`), so a short run and `seit` work.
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

- [ ] A mode in the caller's delivery script for the runner participant: upload the bundle
      through the gateway's file path, send the `ci_starten` post, collect the result post.
- [ ] Trial run with one small commit (a single skill, a few tests); the two
      results must agree.
