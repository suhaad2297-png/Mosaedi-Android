#!/usr/bin/env bash
set -euo pipefail

# نشر إصدار موقّع محليًا إلى GitHub Releases (بديل يدوي عند توقف GitHub Actions).
# المتطلبات:
#   - المتغيرات: KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS, KEY_PASSWORD
#   - أداة GitHub CLI مسجّلة الدخول: gh auth status
#   - Node.js 18+

: "${KEYSTORE_PATH:?اضبط KEYSTORE_PATH على مسار ملف keystore}"
: "${KEYSTORE_PASSWORD:?اضبط KEYSTORE_PASSWORD}"
: "${KEY_ALIAS:?اضبط KEY_ALIAS}"
: "${KEY_PASSWORD:?اضبط KEY_PASSWORD}"

test -f "$KEYSTORE_PATH" || { echo "ملف keystore غير موجود: $KEYSTORE_PATH"; exit 1; }

RUN="${1:-${GITHUB_RUN_NUMBER:-}}"
if [ -z "$RUN" ]; then
  echo "الاستخدام: ./scripts/release.sh <run_number> [ملاحظات التحديث]"
  exit 1
fi
NOTES="${2:-$(git log -1 --pretty=%s 2>/dev/null || echo 'تحديث جديد لتطبيق مساعدي')}"
REPO="${GH_REPO:-suhaad2297-png/Mosaedi-Android}"
VERSION_CODE=$((23 + RUN))
VERSION_NAME="1.0.${RUN}"
TAG="v${VERSION_NAME}"

export GITHUB_RUN_NUMBER="$RUN"
export MOSAEDI_KEYSTORE_PATH="$KEYSTORE_PATH"
export MOSAEDI_KEYSTORE_PASSWORD="$KEYSTORE_PASSWORD"
export MOSAEDI_KEY_ALIAS="$KEY_ALIAS"
export MOSAEDI_KEY_PASSWORD="$KEY_PASSWORD"

./gradlew --no-daemon testDebugUnitTest assembleRelease \
  -PmosaediBackendUrl="${MOSAEDI_BACKEND_URL:-}"

APK_SRC="app/build/outputs/apk/release/app-release.apk"
test -f "$APK_SRC" || { echo "لم يُنتج APK موقّع في $APK_SRC"; exit 1; }

cp -f "$APK_SRC" mosaedi.apk
SIZE_BYTES=$(wc -c < mosaedi.apk | tr -d ' ')
SHA256=$(sha256sum mosaedi.apk | awk '{print $1}')

export REPO TAG VERSION_CODE VERSION_NAME SIZE_BYTES SHA256 NOTES
node -e '
  const fs = require("fs");
  const payload = {
    versionCode: Number(process.env.VERSION_CODE),
    versionName: process.env.VERSION_NAME,
    downloadUrl: `https://github.com/${process.env.REPO}/releases/download/${process.env.TAG}/mosaedi.apk`,
    sizeBytes: Number(process.env.SIZE_BYTES),
    sha256: process.env.SHA256,
    notes: (process.env.NOTES || "تحديث جديد للمساعد").trim().slice(0, 300)
  };
  fs.writeFileSync("latest.json", JSON.stringify(payload, null, 2) + "\n", "utf8");
'

gh release create "$TAG" mosaedi.apk latest.json \
  --repo "$REPO" \
  --title "مساعدي $VERSION_NAME" \
  --notes "$NOTES" \
  --latest

echo "تم نشر الإصدار $TAG بنجاح."
