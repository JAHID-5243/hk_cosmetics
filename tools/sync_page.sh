#!/bin/sh
# Copy the ONE shared page source into both apps.
#
#   shared/index.html  ->  android/app/src/main/assets/index.html
#                      ->  ios/HKCosmetics/index.html
#
# The Android CI workflow re-copies the Android asset at build time;
# for iOS, run this script before archiving in Xcode (or add it as a
# "Copy Page" build phase — see ios/README-DISTRIBUTION.md).
set -e
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)
cp "$ROOT/shared/index.html" "$ROOT/android/app/src/main/assets/index.html"
cp "$ROOT/shared/index.html" "$ROOT/ios/HKCosmetics/index.html"
cp "$ROOT/shared/logo.png" "$ROOT/android/app/src/main/assets/logo.png"
cp "$ROOT/shared/maplibre-gl.js" "$ROOT/android/app/src/main/assets/maplibre-gl.js"
cp "$ROOT/shared/maplibre-gl.css" "$ROOT/android/app/src/main/assets/maplibre-gl.css"
cp "$ROOT/shared/logo.png" "$ROOT/ios/HKCosmetics/logo.png"
cp "$ROOT/shared/maplibre-gl.js" "$ROOT/ios/HKCosmetics/maplibre-gl.js"
cp "$ROOT/shared/maplibre-gl.css" "$ROOT/ios/HKCosmetics/maplibre-gl.css"
echo "synced shared/index.html + logo.png + maplibre-gl.js/css -> android assets + ios bundle"
