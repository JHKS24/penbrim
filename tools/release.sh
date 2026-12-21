#!/bin/bash
set -euo pipefail
umask 077
root="$(cd "$(dirname "$0")/.." && pwd)"
cd "$root"
: "${JAVA_HOME:=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
: "${ANDROID_HOME:=/opt/homebrew/share/android-commandlinetools}"
export JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$ANDROID_HOME}"
keydir="${PENLENS_SIGNING_DIR:-$HOME/Library/Application Support/PenLens Signing}"
tools="$ANDROID_HOME/build-tools/36.0.0"
dest="${1:-$root/release-out}"
if [[ "$#" -gt 0 && "$1" != --* ]]; then shift; else dest="$root/release-out"; fi
mac_zip=""
channel=public
while [[ "$#" -gt 0 ]]; do
  case "$1" in
    --mac-zip) [[ "$#" -ge 2 && -f "$2" ]] || { echo "--mac-zip needs an existing zip." >&2; exit 2; }; mac_zip="$2"; shift 2 ;;
    *) echo "Unknown release option: $1" >&2; exit 2 ;;
  esac
done
mkdir -p "$dest"
if [[ -e "$dest/Penbrim.apk" || -e "$dest/penbrim-update.json" || -e "$dest/Penbrim-Mac.zip" ]]; then
  echo "Choose an empty destination directory." >&2; exit 2
fi
if [[ ! -s "$keydir/penlens-next.p12" || ! -s "$keydir/penlens-next.pass" ]]; then
  echo "Existing PenLens Next signing key is not available. Refusing to create a replacement." >&2; exit 2
fi
./gradlew --offline --max-workers=6 :app:assembleRelease
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
expected_signer=cfbdb0239a29b07c8cbda1a8aece0dd7520895acbfb53d21c3a4f48d48e6d83e
sign() {
  "$tools/zipalign" -f -P 16 4 "$1" "$tmp/aligned.apk"
  "$tools/apksigner" sign --min-sdk-version 33 --ks "$keydir/penlens-next.p12" --ks-type PKCS12 \
    --ks-key-alias penlens-next --ks-pass "file:$keydir/penlens-next.pass" \
    --v4-signing-enabled false --out "$2" "$tmp/aligned.apk"
  "$tools/zipalign" -c -P 16 4 "$2"
  "$tools/apksigner" verify --min-sdk-version 33 --max-sdk-version 37 --print-certs "$2" | grep -Fq "$expected_signer"
}
sign app/build/outputs/apk/release/app-release-unsigned.apk "$tmp/Penbrim.apk"
"$tools/aapt" dump badging "$tmp/Penbrim.apk" > "$tmp/badging"
python3 - "$tmp" "$channel" <<'PY'
import hashlib,json,pathlib,re,sys
root=pathlib.Path(sys.argv[1])
text=(root/'badging').read_text()
m=re.search(r"^package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'",text,re.M)
if not m or m.group(1) != 'kr.penbrim.tablet' or "application-debuggable" in text or "sdkVersion:'33'" not in text or "targetSdkVersion:'37'" not in text:
    raise SystemExit("Unexpected package/SDK/debug settings")
data=(root/'Penbrim.apk').read_bytes()
name='Penbrim.apk'
manifest=root/'penbrim-update.json'
manifest.write_text(json.dumps(dict(
        channel=sys.argv[2],packageName=m.group(1),versionCode=int(m.group(2)),versionName=m.group(3),
        sha256=hashlib.sha256(data).hexdigest(),size=len(data),file=name
    ),sort_keys=True,indent=2)+'\n')
PY
if [[ -n "$mac_zip" ]]; then
  cp "$mac_zip" "$tmp/Penbrim-Mac.zip"
  python3 tools/add-mac-update.py "$tmp/penbrim-update.json" "$tmp/Penbrim-Mac.zip"
  mv "$tmp/Penbrim-Mac.zip" "$dest/"
fi
mv "$tmp/Penbrim.apk" "$tmp/penbrim-update.json" "$dest/"
