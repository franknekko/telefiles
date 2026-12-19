#!/bin/zsh
# Brings the current code of the three apps into this repo and pushes it to GitHub.
# With "apk" it also attaches the current Android APK as a release (named after its versionCode).
#   ./publish.sh "Was ist neu"        – code only
#   ./publish.sh "Was ist neu" apk    – code and APK release
set -e
cd "${0:A:h}"
SRC=/Users/taansl/VibeCoding
MSG=${1:-"Neuer Stand"}
EX=(--exclude=node_modules --exclude=dist --exclude=.wrangler --exclude='.env*' --exclude='*.local' --exclude=.admin-key.txt
    --exclude=.DS_Store --exclude=build --exclude=.build --exclude=.gradle --exclude=.kotlin --exclude=local.properties
    --exclude='*.apk' --exclude='*.zip' --exclude='*.app' --exclude=.git --exclude=.idea --exclude=.swiftpm --exclude=.vscode
    --exclude=.claude --exclude='*.keystore' --exclude='*.jks')
rsync -a --delete "${EX[@]}" $SRC/TelefilesWeb/ web/
rsync -a --delete "${EX[@]}" $SRC/TelefilesAndroid/ android/
rsync -a --delete "${EX[@]}" $SRC/Telefiles/ mac/

# never publish secrets: the admin key and the Telegram API hash must not be anywhere in here
KEY=$(cat $SRC/TelefilesWeb/worker/.admin-key.txt)
HASH=$(grep -h VITE_API_HASH $SRC/TelefilesWeb/.env.local | cut -d= -f2)
if grep -rqF -- "$KEY" web android mac || grep -rqF -- "$HASH" web android mac; then echo "STOPP: geheimer Schlüssel im Code gefunden – nichts hochgeladen."; exit 1; fi

git add -A
if git diff --cached --quiet; then echo "Code unverändert."; else
  git commit -qm "$MSG

Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>"
  git push -q
  echo "Code hochgeladen."
fi

if [[ "$2" == apk ]]; then
  APK=$SRC/TelefilesAndroid/app/build/outputs/apk/release/app-release.apk
  AAPT=$(ls -d ~/Library/Android/sdk/build-tools/*/ | tail -1)aapt
  CODE=$($AAPT dump badging $APK | sed -nE "s/.*versionCode='([0-9]+)'.*/\1/p")
  NAME=$($AAPT dump badging $APK | sed -nE "s/.*versionName='([^']+)'.*/\1/p")
  cp $APK /tmp/Telefiles-Android-$CODE.apk
  gh release create "android-$CODE" /tmp/Telefiles-Android-$CODE.apk --title "Android $NAME" --notes "$MSG"
  rm /tmp/Telefiles-Android-$CODE.apk
  echo "Release android-$CODE erstellt."
fi
