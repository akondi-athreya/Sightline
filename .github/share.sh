#!/usr/bin/env bash
# Builds the test app for phones and puts it where the app's update pop-up looks (the release
# "test-app"). Does nothing when this version name is there already.
set -euo pipefail
TAG=test-app
name=$(grep '^sightline.versionName=' gradle.properties | cut -d= -f2)
code=$(git rev-list --count HEAD)
mkdir -p shared

old=0
if gh release view "$TAG" > /dev/null 2>&1; then
  gh release download "$TAG" -p update.json -D shared --clobber || true
fi
if [ -f shared/update.json ]; then
  if [ "$(jq -r .versionName shared/update.json)" = "$name" ]; then echo "$name is shared already"; exit 0; fi
  old=$(jq -r .versionCode shared/update.json)
fi
if [ "$code" -le "$old" ]; then echo "versionCode $code must be above $old, or no phone will take it"; exit 1; fi

./gradlew :app:assembleDebug -Psightline.forPhones
file="Sightline-$name-$code.apk"
cp app/build/outputs/apk/debug/app-debug.apk "shared/$file"
# The changelog's points for this version, on one line each; the pop-up shows the first four.
notes=$(awk -v v="## $name " 'index($0, v) == 1 {on = 1; next} /^## / {on = 0} on' CHANGELOG.md |
  awk '/^- /{if (p) print p; p = substr($0, 3); next} /^  /{if (p) {sub(/^ +/, " "); p = p $0}; next} {if (p) print p; p = ""} END {if (p) print p}' |
  jq -R . | jq -s '.[:4]')
jq -n --argjson code "$code" --arg name "$name" --arg file "$file" --argjson notes "$notes" \
  --argjson size "$(stat -c %s "shared/$file")" --arg sum "$(sha256sum "shared/$file" | cut -d' ' -f1)" \
  '{versionCode: $code, versionName: $name, file: $file, size: $size, sha256: $sum, notes: $notes}' > shared/update.json
cat shared/update.json

gh release view "$TAG" > /dev/null 2>&1 ||
  gh release create "$TAG" --prerelease --target "$(git rev-parse HEAD)" --title "Sightline test app" \
    --notes "The newest test build. Signed with a public debug key, so only take it from here."
# The app first: update.json must never name a file that isn't there yet.
gh release upload "$TAG" "shared/$file" --clobber
gh release upload "$TAG" shared/update.json --clobber
# Keep the last three.
gh release view "$TAG" --json assets --jq '[.assets[] | select(.name | endswith(".apk"))] | sort_by(.createdAt) | reverse | .[3:][].name' |
  while read -r gone; do gh release delete-asset "$TAG" "$gone" -y; done
