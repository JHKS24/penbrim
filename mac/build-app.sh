#!/bin/zsh
set -euo pipefail
cd "${0:A:h}"
public=false
for arg in "$@"; do
    case $arg in
        --public) public=true ;;
        *) echo "Unknown option: $arg" >&2; exit 2 ;;
    esac
done
unset HTTPS_PROXY HTTP_PROXY https_proxy http_proxy ALL_PROXY all_proxy

swift build -c release --product PenLens

version=1.0.0
build=380
app=build.noindex/Penbrim.app
rm -rf build.noindex/Penbrim.app build.noindex/AppIcon.iconset
mkdir -p "$app/Contents/MacOS" "$app/Contents/Resources"
cp .build/release/PenLens "$app/Contents/MacOS/PenLens"
cp -R Sources/PenLens/Resources/{ko,en}.lproj "$app/Contents/Resources/"
cp ../app/src/main/assets/licenses/Lucide-LICENSE.txt "$app/Contents/Resources/"
cp -R .build/release/PenLensMac_PenLensSync.bundle "$app/Contents/Resources/"
cp -R .build/release/SwiftMath_SwiftMath.bundle "$app/Contents/Resources/"

cat > "$app/Contents/Info.plist" <<PLIST
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>CFBundleIdentifier</key><string>kr.penbrim.mac</string>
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
    <key>PenbrimPersonal</key><false/>
    <key>CFBundleShortVersionString</key><string>$version</string>
    <key>CFBundleVersion</key><string>$build</string>
    <key>CFBundleLocalizations</key><array><string>ko</string><string>en</string></array>
    <key>CFBundleDevelopmentRegion</key><string>ko</string>
    <key>LSMinimumSystemVersion</key><string>14.0</string>
    <key>LSApplicationCategoryType</key><string>public.app-category.productivity</string>
    <key>NSHighResolutionCapable</key><true/>
    <key>NSLocalNetworkUsageDescription</key><string>허용한 태블릿과 노트를 동기화하고 선택한 음성을 이 Mac에서 글로 바꿉니다.</string>
    <key>NSSupportsAutomaticTermination</key><false/>
</dict>
</plist>
PLIST

swiftc -O -o build.noindex/icon scripts/icon.swift
build.noindex/icon build.noindex/AppIcon.iconset
iconutil -c icns -o "$app/Contents/Resources/AppIcon.icns" build.noindex/AppIcon.iconset

if $public; then
    signing="${PENLENS_SIGNING_DIR:-$HOME/Library/Application Support/PenLens Signing}"
    keychain="$signing/penlens-mac-signing.keychain-db"
    identity="${PENLENS_SIGN:-PenLens Local Code Signing}"
    strip -S -x "$app/Contents/MacOS/PenLens"
    codesign --force --options runtime --timestamp=none --keychain "$keychain" --sign "$identity" "$app"
else
    identity="${PENLENS_SIGN:--}"
    codesign --force --options runtime --timestamp=none --sign "${identity:--}" "$app"
fi
codesign --verify --strict "$app"
echo "Signed: ${identity:-ad hoc}"
echo "Built: $PWD/$app ($version, build $build)"

if $public; then
    zip=build.noindex/Penbrim-Mac.zip
    rm -f "$zip"
    ditto -c -k --norsrc --keepParent "$app" "$zip"
    echo "Zipped: $PWD/$zip ($(shasum -a 256 "$zip" | cut -c1-64))"
fi
