#!/system/bin/sh
# ci-runner job executor.
#
# Usage: job.sh <jobdir> <kennung> <sha> <voll 0|1>
#
# Runs inside the runner device: unpacks the git bundle (<jobdir>/bundle.bin)
# into a fresh checkout inside the PRoot Alpine userland, checks out <sha>,
# runs the repository's own proof script unchanged (`sh ci/beleg_abschluss.sh
# <sha>`), and leaves the proof JSON as <jobdir>/beleg.json.
#
# The userland lives under the runner's runtime directory (CI_RUNTIME_DIR,
# configured per installation): <runtime>/rootfs is the Alpine aarch64 rootfs
# and <runtime>/bin holds the proot binary. Per job: <jobdir>/work is the
# checkout, <jobdir>/shared is bound to the guest's shared directory
# (CI_GUEST_SHARED), <jobdir>/tmp is the guest's /tmp. Nothing from one job
# is visible to the next.
#
# Exit code = the proof script's exit code (124 = time limit hit is enforced
# by the app, which kills this process).
set -u

JOBDIR="${1:?jobdir}"
KENNUNG="${2:?kennung}"
SHA="${3:?sha}"
VOLL="${4:-0}"

C="${CI_RUNTIME_DIR:-}"
[ -n "$C" ] || { echo "job: CI_RUNTIME_DIR nicht gesetzt (Konfiguration: runtime_dir)" >&2; exit 2; }
S="${CI_GUEST_SHARED:-}"
[ -n "$S" ] || { echo "job: CI_GUEST_SHARED nicht gesetzt (Konfiguration: guest_shared)" >&2; exit 2; }
# Optional per-installation environment for the proof run (e.g. CI_TEST_FRIST,
# CI_FRIST_TESTS): key=value lines, sourced into the job's environment.
if [ -r "$C/extra.env" ]; then
	set -a
	. "$C/extra.env"
	set +a
fi
export LD_LIBRARY_PATH="$C/bin"
export PROOT_LOADER="$C/bin/proot-loader"
export PROOT_TMP_DIR="$C/tmp"
export TMPDIR="$C/tmp"
export PROOT_NO_SECCOMP=1

mkdir -p "$JOBDIR/work" "$JOBDIR/shared" "$JOBDIR/tmp" || {
	echo "job: Arbeitsverzeichnis nicht anlegbar: $JOBDIR" >&2
	exit 2
}

# The inner script runs inside the guest: checkout, proof, done.
# Facts measured inside the userland (the app supplies CI_ART, CI_INSTANZ,
# CI_RECHNER, CI_OS_FASSUNG, CI_KERNEL, CI_ARCH, CI_KERNE); CI_ROOTFS,
# CI_ROOT, CI_SHIZUKU and CI_WERKZEUGE are measured here.
INNER="$JOBDIR/.inner.sh"
cat > "$INNER" <<'INNEN'
#!/bin/sh
set -u
SHA="${1:?sha}"
VOLL="${2:-0}"
export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
# Before the checkout there is no werkzeuge.txt yet — the clone itself needs
# git. Bootstrap PATH: every version in the tool store (later replaced by the
# strict per-test composition from werkzeuge.txt + global pins).
for _d in /job/tools/*/*/bin; do
	[ -d "$_d" ] && PATH="$_d:$PATH"
done
export PATH
# TMPDIR im Gast ist /tmp (Bind auf jobdir/tmp); der Hostwert der App zeigt
# auf einen Pfad, den es im Gast nicht gibt (mktemp scheitert sonst).
export TMPDIR=/tmp TMP=/tmp TEMP=/tmp
# No .pyc in the checkout: importing the proof's own modules (mutcache etc.)
# would write __pycache__ into the repo and make the worktree dirty
# (measured: tools/beleg/__pycache__/mutcache.cpython-314.pyc after
# 'gegenproben'). The caller's sandbox has this set; the runner must too.
export PYTHONDONTWRITEBYTECODE=1
cd /job/work || exit 2

echo "== git clone bundle"
git clone -q /job/bundle.bin /job/work/repo 2>&1 || { echo "git clone gescheitert"; exit 2; }
cd /job/work/repo || exit 2
git checkout -q "$SHA" 2>&1 || { echo "checkout $SHA gescheitert"; exit 2; }
echo "== HEAD $(git rev-parse HEAD)"
# History per repository: the proof cache lives outside the throwaway
# checkout and carries over from job to job.
if [ -d /job/hist ]; then
	ln -sfn /job/hist/beleg-cache /job/work/repo/beleg-cache
	# der Link ist ein lokaler Cache-Zugang, kein Inhalt des Repos: in die
	# lokale Ausschlussdatei, sonst gilt der Arbeitsbaum als "nicht sauber".
	grep -qxF beleg-cache .git/info/exclude 2>/dev/null || echo beleg-cache >> .git/info/exclude
fi
# Tools a test declares (werkzeuge.txt: name==version) take precedence in
# the PATH: they come from the versioned tool store (/job/tools/<name>/
# <version>/bin). The standard lint tools (ruff, shellcheck, ty, pwsh,
# actionlint) and the runner's own base (python3, age, git, bash, curl) stay
# in the userland at their latest version. A declared version that is
# missing aborts the run with its name.
if [ -d /job/tools ]; then
	TP=""
	if [ -f /job/tools/pins.txt ]; then
		while IFS= read -r zeile; do
			case "$zeile" in ''|'#'*) continue ;; esac
			n="${zeile%%==*}"; v="${zeile#*==}"
			d="/job/tools/$n/$v/bin"
			if [ -x "$d/$n" ]; then TP="$d:$TP"
			else echo "Werkzeug fehlt im Speicher: $n==$v (globaler Pin) -- der Test besorgt es selbst"; fi
		done < /job/tools/pins.txt
	fi
	for w in $(find . -name werkzeuge.txt -not -path './.git/*' | sort); do
		while IFS= read -r zeile; do
			case "$zeile" in ''|'#'*) continue ;; esac
			zeile="${zeile%%#*}"; zeile="$(printf '%s' "$zeile" | tr -d ' \t\r')"
			[ -n "$zeile" ] || continue
			n="${zeile%%==*}"; v="${zeile#*==}"
			d="/job/tools/$n/$v/bin"
			if [ ! -x "$d/$n" ]; then
				echo "Werkzeug fehlt im Speicher: $n==$v ($w) -- der Test besorgt es selbst"
				continue
			fi
			case ":$TP:" in *":$d:"*) ;; *) TP="$d:$TP" ;; esac
		done < "$w"
	done
	[ -n "$TP" ] && export PATH="$TP:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
	echo "== Werkzeuge: $TP"
fi

if [ "$VOLL" = "1" ]; then
	export BELEG_VOLL=1
fi
export CI_ROOTFS="Alpine $(cat /etc/alpine-release 2>/dev/null) / PRoot"
export CI_ROOT="nein"
export CI_SHIZUKU="nein"
export CI_WERKZEUGE="$(python3 - <<'PY' 2>/dev/null
import json, subprocess
w = {}
for n, b in (("git", ["git", "--version"]), ("python3", ["python3", "--version"]),
             ("bash", ["bash", "--version"]), ("shellcheck", ["shellcheck", "--version"]),
             ("ruff", ["ruff", "--version"]), ("actionlint", ["actionlint", "-version"]),
             ("ty", ["ty", "--version"])):
    try:
        r = subprocess.run(b, capture_output=True, text=True, timeout=20)
        zeilen = (r.stdout or r.stderr).strip().splitlines()
        # die erste Zeile MIT Ziffer (shellcheck: Titelzeile ohne Version, Version in Zeile 2)
        w[n] = next((z for z in zeilen if any(c.isdigit() for c in z)), zeilen[0] if zeilen else "")
    except Exception:
        pass
print(json.dumps(w))
PY
)"
# woa-l Runner-Modus (s25, 15:44): Beleg neben den Klon, Einspielen nur mit
# Arbeits-Token des Auftraggebers.
# Runner-Werte nur fuer den Beleg selbst. BELEG_DATEI/BELEG_LOGS werden NICHT
# gesetzt: der Runner-Modus nimmt dann den Vorgabepfad neben dem Klon
# (/job/work/beleg.json) -- und kein Test erbt einen gesetzten Pfad aus der
# Umgebung (Befund: ci/tests test_runner_schreibt_neben_den_klon).
# Die Tests laufen hier mit CI_TEST_PARALLEL=1: unter Last (3 Ordner parallel)
# reisst der 30-s-Zeitrahmen einzelner Waeschter-Tests (gemessen 17.12.).
export CI_TEST_PARALLEL=1
RUNNER_UMG=""
if [ -s /job/arbeits.age ] && [ -r /run/age.key ]; then
	age -d -i /run/age.key /job/arbeits.age > /job/briefkasten.token 2>/dev/null || {
		echo "age-Entschluesselung des Arbeits-Tokens gescheitert"; exit 2; }
	chmod 600 /job/briefkasten.token
	cat > /job/briefkasten.conf <<EOF
BRIEFKASTEN_URLS="${CI_GATEWAY_URLS:-}"
BRIEFKASTEN_TOKEN_DATEI=/job/briefkasten.token
MINIS_INSTANZ=${CI_AUFTRAGGEBER:-}
EOF
	chmod 600 /job/briefkasten.conf
	mkdir -p /job/skills
	RUNNER_UMG="RUNNER_EINSPIELEN=ja BRIEFKASTEN_KONFIG=/job/briefkasten.conf SKILLABGLEICH_SKILLS=/job/skills"
	echo "== Einspielen aktiv (Arbeits-Token entschluesselt, Konf temp)"
fi
echo "== Beleg: sh ci/beleg_abschluss.sh $SHA"
if [ ! -f ci/beleg_abschluss.sh ]; then
	echo "ci/beleg_abschluss.sh fehlt im Bundle"
	exit 2
fi
if [ -n "$RUNNER_UMG" ]; then
	env $RUNNER_UMG sh ci/beleg_abschluss.sh "$SHA"
else
	sh ci/beleg_abschluss.sh "$SHA"
fi
rc=$?
echo "== beleg_abschluss rc=$rc"
exit $rc
INNEN
# SHA und VOLL gehen als Argumente in die innere Ablage (SHELL-Variablen
# wandern nicht in eine neue Sh-Sitzung): $1 = sha, $2 = voll (0|1).
INNER="$INNER"
chmod 755 "$INNER"

# Run the proof inside the userland. /job -> jobdir, the guest's shared
# directory -> jobdir/shared, /tmp -> jobdir/tmp. The runner's age key is
# bound read-only when the app names it (CI_AGE_KEY); without a key no
# arbeits.age is decrypted.
AGEBIND=""
[ -n "${CI_AGE_KEY:-}" ] && [ -r "$CI_AGE_KEY" ] && AGEBIND="-b $CI_AGE_KEY:/run/age.key"
# Android's own filesystem for privileged commands (su / Shizuku shim in the
# userland needs the linker and libs). Bound only when present.
SYSBIND=""
for d in /system /system_ext /vendor /apex /product /linkerconfig; do
	[ -e "$d" ] && SYSBIND="$SYSBIND -b $d:$d"
done
# History per repository (proofs + mutation cache), persistent across jobs.
HISTBIND=""
if [ -n "${CI_HISTORY_DIR:-}" ]; then
	REPO="${CI_REPO:-default}"
	HIST="$CI_HISTORY_DIR/$REPO"
	mkdir -p "$HIST/belege" "$HIST/beleg-cache" 2>/dev/null
	# predecessor proofs into the job's proof directory (the script derives
	# its selection from the valid ones there); the new proof goes back after.
	cp "$HIST"/belege/*.json "$JOBDIR/work/" 2>/dev/null
	HISTBIND="-b $HIST:/job/hist"
fi
# Privileged-exec bridge: the guest's android-shizuku-cli shim writes a
# command to <jobdir>/su.req; this host-side loop (app uid, OUTSIDE proot --
# su inside proot is denied) runs 'su -c' and puts the answer back as
# su.out / su.err / su.rc. The guest shim reads them and prints the JSON.
SU="${SU_BIN:-}"
if [ -z "$SU" ]; then
	for d in /system_ext/bin/su /system/bin/su /system/xbin/su; do
		[ -x "$d" ] && SU="$d" && break
	done
fi
su_bruecke() {
	while [ ! -e "$JOBDIR/.su_stop" ]; do
		if [ -f "$JOBDIR/su.req" ]; then
			_cmd="$(cat "$JOBDIR/su.req" 2>/dev/null)"
			rm -f "$JOBDIR/su.req"
			if [ -n "$SU" ]; then
				"$SU" -c "$_cmd" > "$JOBDIR/su.out.tmp" 2> "$JOBDIR/su.err.tmp"
				echo $? > "$JOBDIR/su.rc.tmp"
			else
				: > "$JOBDIR/su.out.tmp"
				echo "kein su auf dem Geraet" > "$JOBDIR/su.err.tmp"
				echo 69 > "$JOBDIR/su.rc.tmp"
			fi
			mv "$JOBDIR/su.out.tmp" "$JOBDIR/su.out"
			mv "$JOBDIR/su.err.tmp" "$JOBDIR/su.err"
			mv "$JOBDIR/su.rc.tmp" "$JOBDIR/su.rc"
		fi
		sleep 0.2
	done
}
rm -f "$JOBDIR/.su_stop" "$JOBDIR/su.req" "$JOBDIR/su.out" "$JOBDIR/su.err" "$JOBDIR/su.rc" 2>/dev/null
su_bruecke &
SUBRIDGE=$!

"$C/bin/proot" -0 -r "$C/rootfs" \
	-b /proc -b /dev -b /sys \
	-b "$JOBDIR:/job" \
	-b "$JOBDIR/shared:$S" \
	-b "$JOBDIR/tmp:/tmp" \
	-b "$C/tools:/job/tools" \
	$SYSBIND \
	$HISTBIND \
	$AGEBIND \
	-w /job /bin/sh /job/.inner.sh "$SHA" "$VOLL"
rc=$?

# Stop the privileged-exec bridge and remove its request/answer files.
touch "$JOBDIR/.su_stop" 2>/dev/null
kill "$SUBRIDGE" 2>/dev/null
rm -f "$JOBDIR/.su_stop" "$JOBDIR/su.req" "$JOBDIR/su.out" "$JOBDIR/su.err" "$JOBDIR/su.rc" \
      "$JOBDIR/su.out.tmp" "$JOBDIR/su.err.tmp" "$JOBDIR/su.rc.tmp" 2>/dev/null

# The proof JSON: the app reads <jobdir>/beleg.json. The caller's script may
# write it directly there (guest /job/beleg.json) or under the guest's
# shared directory (mapped to <jobdir>/shared).
if [ ! -s "$JOBDIR/beleg.json" ]; then
	for f in "$JOBDIR"/work/beleg.json \
	         "$JOBDIR"/shared/shared/woa-l/belege/"$SHA".json \
	         "$JOBDIR"/shared/belege/"$SHA".json; do
		if [ -s "$f" ]; then
			cp "$f" "$JOBDIR/beleg.json" 2>/dev/null && break
		fi
	done
fi
# The new proof goes into the repository's history (for the next selection).
if [ -n "${CI_HISTORY_DIR:-}" ] && [ -s "$JOBDIR/beleg.json" ]; then
	mkdir -p "$HIST/belege" 2>/dev/null
	cp "$JOBDIR/beleg.json" "$HIST/belege/$SHA.json" 2>/dev/null
fi
# Das Arbeits-Token war nur fuer diesen Lauf da: Temp-Konf und Token weg.
rm -f "$JOBDIR/briefkasten.token" "$JOBDIR/arbeits.age" "$JOBDIR/briefkasten.conf" 2>/dev/null || true
exit $rc
