#!/bin/zsh
# Telefiles Mac: ./build.sh            -> schneller Debug-Build und Start (zum Testen)
#                ./build.sh --package  -> fertige Telefiles.app + Telefiles-Mac.zip (Release, signiert)
#                ./build.sh --package --open -> danach App öffnen
set -euo pipefail
cd "${0:A:h}"
if [[ "${1:-}" != "--package" ]]; then
  swift build 2>&1 | grep -E "error:|Build complete"
  pkill -x Telefiles 2>/dev/null || true
  exec .build/debug/Telefiles
fi
swift build -c release 2>&1 | grep -E "error:|Build complete"
APP=Telefiles.app; F=$APP/Contents/Frameworks
rm -rf $APP; mkdir -p $APP/Contents/MacOS $F $APP/Contents/Resources
cp .build/release/Telefiles $APP/Contents/MacOS/Telefiles
cp packaging/Info.plist $APP/Contents/Info.plist
cp packaging/AppIcon.icns $APP/Contents/Resources/AppIcon.icns
TD=/opt/homebrew/opt/tdlib/lib/libtdjson.1.8.69.dylib
SSL=/opt/homebrew/opt/openssl@4/lib
cp $TD $F/; cp $SSL/libssl.4.dylib $SSL/libcrypto.4.dylib $F/; chmod u+w $F/*
install_name_tool -id @rpath/libtdjson.1.8.69.dylib $F/libtdjson.1.8.69.dylib 2>/dev/null
install_name_tool -id @loader_path/libssl.4.dylib $F/libssl.4.dylib 2>/dev/null
install_name_tool -id @loader_path/libcrypto.4.dylib $F/libcrypto.4.dylib 2>/dev/null
for lib in ssl crypto; do
  install_name_tool -change $SSL/lib$lib.4.dylib @loader_path/lib$lib.4.dylib $F/libtdjson.1.8.69.dylib 2>/dev/null || true
  install_name_tool -change /opt/homebrew/Cellar/openssl@4/4.1.0/lib/lib$lib.4.dylib @loader_path/lib$lib.4.dylib $F/libssl.4.dylib 2>/dev/null || true
done
install_name_tool -change $TD @rpath/libtdjson.1.8.69.dylib $APP/Contents/MacOS/Telefiles 2>/dev/null
install_name_tool -add_rpath @executable_path/../Frameworks $APP/Contents/MacOS/Telefiles 2>/dev/null
codesign --force --deep --sign - $APP 2>&1 | tail -1
codesign -v $APP
if otool -L $F/*.dylib $APP/Contents/MacOS/Telefiles | grep -q homebrew; then echo "WARNUNG: Homebrew-Verweise übrig"; fi
rm -f Telefiles-Mac.zip; ditto -c -k --keepParent $APP Telefiles-Mac.zip
echo "Fertig: $PWD/$APP und Telefiles-Mac.zip"
[[ "${2:-}" == "--open" ]] && { pkill -x Telefiles 2>/dev/null || true; open $APP; }
