#!/bin/zsh
set -euo pipefail
umask 077

identity="PenLens Local Code Signing"
dir="$HOME/Library/Application Support/PenLens Signing"
keychain="$dir/penlens-mac-signing.keychain-db"
passfile="$dir/penlens-mac-keychain.pass"
mkdir -p "$dir"

if [[ -f $keychain && -s $passfile ]]; then
    security unlock-keychain -p "$(<"$passfile")" "$keychain"
    if security find-identity -p codesigning "$keychain" | grep -Fq "$identity"; then
        echo "Signing identity already set up: $identity"
        exit 0
    fi
fi
[[ -e $keychain ]] && { echo "A keychain exists without the identity: $keychain. Move it away first." >&2; exit 2; }

openssl=/opt/homebrew/opt/openssl@3/bin/openssl
[[ -x $openssl ]] || { echo "Needs Homebrew openssl@3 (p12 must be written with -legacy for security import)." >&2; exit 2; }

head -c 24 /dev/urandom | base64 | tr -d '/+=' > "$passfile"
pass="$(<"$passfile")"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT

cat > "$tmp/openssl.cnf" <<EOF
[req]
distinguished_name = dn
x509_extensions = ext
prompt = no
[dn]
CN = $identity
[ext]
keyUsage = critical, digitalSignature
extendedKeyUsage = critical, codeSigning
basicConstraints = critical, CA:false
EOF
"$openssl" req -x509 -newkey rsa:3072 -nodes -keyout "$tmp/key.pem" -out "$tmp/cert.pem" \
    -days 7300 -config "$tmp/openssl.cnf" -extensions ext 2>/dev/null
"$openssl" pkcs12 -export -legacy -out "$tmp/id.p12" -inkey "$tmp/key.pem" -in "$tmp/cert.pem" \
    -name "$identity" -passout "file:$passfile"

before=("${(@f)$(security list-keychains -d user | sed -e 's/^ *"//' -e 's/"$//')}")
security create-keychain -p "$pass" "$keychain"
security list-keychains -d user -s "${before[@]}"
security set-keychain-settings "$keychain"
security unlock-keychain -p "$pass" "$keychain"
security import "$tmp/id.p12" -k "$keychain" -P "$pass" -T /usr/bin/codesign >/dev/null
security set-key-partition-list -S apple-tool:,apple:,codesign: -s -k "$pass" "$keychain" >/dev/null

security find-identity -p codesigning "$keychain" | grep -F "$identity"
echo "Keychain: $keychain"
echo "Back up the folder above together with the Android signing key; a new identity means one Keychain prompt per user after the next update."
