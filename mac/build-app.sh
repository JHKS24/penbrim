#!/bin/zsh
set -euo pipefail
cd "${0:A:h}"
install=false public=false
for arg in "$@"; do
    case $arg in
        --install) install=true ;;
        --public) public=true ;;
        *) echo "Unknown option: $arg" >&2; exit 2 ;;
    esac
done

swift build -c release --product PenLens

version=1.0.10
build=280
app=build.noindex/Penbrim.app
rm -rf build.noindex/Penbrim.app build.noindex/AppIcon.iconset
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp .build/release/PenLens "$app/Contents/MacOS/PenLens"
cp -R Sources/PenLens/Resources/{ko,en}.lproj "$app/Contents/Resources/"
cp -R .build/release/PenLensMac_PenLensSync.bundle "$app/Contents/Resources/"
cp -R .build/release/SwiftMath_SwiftMath.bundle "$app/Contents/Resources/"

cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>kr.penlens.mac</string>
    <key>CFBundleName</key><string>Penbrim</string>
    <key>CFBundleDisplayName</key><string>Penbrim</string>
    <key>CFBundleExecutable</key><string>PenLens</string>
    <key>CFBundleIconFile</key><string>AppIcon</string>
    <key>CFBundlePackageType</key><string>APPL</string>
    <key>UTExportedTypeDeclarations</key><array><dict>
        <key>UTTypeIdentifier</key><string>kr.penlens.page-slots</string>
        <key>UTTypeDescription</key><string>Penbrim Page Selection</string>
        <key>UTTypeConformsTo</key><array><string>public.json</string></array>
    </dict></array>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$build</string>
    <key>CFBundleLocalizations</key><array><string>ko</string><string>en</string></array>
    <key>CFBundleDevelopmentRegion</key><string>ko</string>
    <key>LSMinimumSystemVersion</key><string>14.0</string>
    <key>LSApplicationCategoryType</key><string>public.app-category.productivity</string>
    <key>NSHighResolutionCapable</key><true/>
    <key>NSSupportsAutomaticTermination</key><false/>
</dict>
</plist>
PLIST

swiftc -O -o build.noindex/icon scripts/icon.swift
build.noindex/icon build.noindex/AppIcon.iconset
iconutil -c icns -o "$app/Contents/Resources/AppIcon.icns" build.noindex/AppIcon.iconset

if [[ -f oauth-client.json ]]; then
    cp oauth-client.json "$app/Contents/Resources/oauth-client.json"
    echo "OAuth client: built in"
else
    echo "OAuth client: none built in (the app asks for the JSON file)"
fi

if $public; then
    [[ -f oauth-client.json ]] || { echo "The public build needs mac/oauth-client.json built in." >&2; exit 2; }
    signing="$HOME/Library/Application Support/PenLens Signing"
    keychain="$signing/penlens-mac-signing.keychain-db"
    [[ -f $keychain && -s $signing/penlens-mac-keychain.pass ]] || { echo "Run ./setup-signing.sh first." >&2; exit 2; }
    security unlock-keychain -p "$(<"$signing/penlens-mac-keychain.pass")" "$keychain"
    identity="PenLens Local Code Signing"
    strip -S -x "$app/Contents/MacOS/PenLens"
    codesign --force --options runtime --timestamp=none --keychain "$keychain" --sign "$identity" "$app"
else
    identity=${PENLENS_SIGN:-$(security find-identity -v -p codesigning | sed -n 's/.*"\(Apple Development:[^"]*\)".*/\1/p' | head -1)}
    codesign --force --options runtime --timestamp=none --sign "${identity:--}" "$app"
fi
codesign --verify --strict "$app"
echo "Signed: ${identity:-ad hoc}"
echo "Built: $PWD/$app ($version, build $build)"

if $public; then
    zip=build.noindex/Penbrim-Mac.zip
    rm -f "$zip"
    ditto -c -k --sequesterRsrc --keepParent "$app" "$zip"
    echo "Zipped: $PWD/$zip ($(shasum -a 256 "$zip" | cut -c1-64))"
fi

if $install; then
    osascript -e 'tell application id "kr.penlens.mac" to quit' >/dev/null 2>&1 || true
    rm -rf /Applications/Penbrim.app
    ditto "$app" /Applications/Penbrim.app
    echo "Installed: /Applications/Penbrim.app"
fi
