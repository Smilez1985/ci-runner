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
# The userland: /data/local/tmp/ci-runner/rootfs (Alpine, aarch64) with the
# proot binary in /data/local/tmp/ci-runner/bin. Per job: <jobdir>/work is
# the checkout, <jobdir>/var-minis is the guest's /var/minis, <jobdir>/tmp
# the guest's /tmp. Nothing from one job is visible to the next.
#
# Exit code = the proof script's exit code (124 = time limit hit is enforced
# by the app, which kills this process).
set -u

JOBDIR="${1:?jobdir}"
KENNUNG="${2:?kennung}"
SHA="${3:?sha}"
VOLL="${4:-0}"

C=/data/local/tmp/ci-runner
export LD_LIBRARY_PATH="$C/bin"
export PROOT_LOADER="$C/bin/proot-loader"
export PROOT_TMP_DIR="$C/tmp"
export TMPDIR="$C/tmp"
export PROOT_NO_SECCOMP=1

mkdir -p "$JOBDIR/work" "$JOBDIR/var-minis" "$JOBDIR/tmp" || {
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
cd /job/work || exit 2

echo "== git clone bundle"
git clone -q /job/bundle.bin /job/work/repo 2>&1 || { echo "git clone gescheitert"; exit 2; }
cd /job/work/repo || exit 2
git checkout -q "$SHA" 2>&1 || { echo "checkout $SHA gescheitert"; exit 2; }
echo "== HEAD $(git rev-parse HEAD)"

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
export BELEG_DATEI=/job/beleg.json
export BELEG_LOGS=/job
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
	export RUNNER_EINSPIELEN=ja
	export BRIEFKASTEN_KONFIG=/job/briefkasten.conf
	export SKILLABGLEICH_SKILLS=/job/skills
	echo "== Einspielen aktiv (Arbeits-Token entschluesselt, Konf temp)"
fi
echo "== Beleg: sh ci/beleg_abschluss.sh $SHA"
if [ ! -f ci/beleg_abschluss.sh ]; then
	echo "ci/beleg_abschluss.sh fehlt im Bundle"
	exit 2
fi
sh ci/beleg_abschluss.sh "$SHA"
rc=$?
echo "== beleg_abschluss rc=$rc"
exit $rc
INNEN
# SHA und VOLL gehen als Argumente in die innere Ablage (SHELL-Variablen
# wandern nicht in eine neue Sh-Sitzung): $1 = sha, $2 = voll (0|1).
INNER="$INNER"
chmod 755 "$INNER"

# Run the proof inside the userland. /job -> jobdir, /var/minis -> jobdir/var-minis,
# /tmp -> jobdir/tmp. The runner's age key is bound read-only when the app
# names it (CI_AGE_KEY); without a key no arbeits.age is decrypted.
AGEBIND=""
[ -n "${CI_AGE_KEY:-}" ] && [ -r "$CI_AGE_KEY" ] && AGEBIND="-b $CI_AGE_KEY:/run/age.key"
"$C/bin/proot" -0 -r "$C/rootfs" \
	-b /proc -b /dev -b /sys \
	-b "$JOBDIR:/job" \
	-b "$JOBDIR/var-minis:/var/minis" \
	-b "$JOBDIR/tmp:/tmp" \
	$AGEBIND \
	-w /job /bin/sh /job/.inner.sh "$SHA" "$VOLL"
rc=$?

# The proof JSON: the app reads <jobdir>/beleg.json. The caller's script may
# write it directly there (guest /job/beleg.json) or under /var/minis.
if [ ! -s "$JOBDIR/beleg.json" ]; then
	for f in "$JOBDIR"/var-minis/shared/woa-l/belege/"$SHA".json \
	         "$JOBDIR"/var-minis/belege/"$SHA".json; do
		if [ -s "$f" ]; then
			cp "$f" "$JOBDIR/beleg.json" 2>/dev/null && break
		fi
	done
fi
# Das Arbeits-Token war nur fuer diesen Lauf da: Temp-Konf und Token weg.
rm -f "$JOBDIR/briefkasten.token" "$JOBDIR/arbeits.age" "$JOBDIR/briefkasten.conf" 2>/dev/null || true
exit $rc
