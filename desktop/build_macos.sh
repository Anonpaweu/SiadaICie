#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
BUILD_DIR="${SCRIPT_DIR}/build"
DIST_DIR="${SCRIPT_DIR}/dist"
ICONSET_DIR="${BUILD_DIR}/siadaicie.iconset"
ICNS_PATH="${SCRIPT_DIR}/siadaicie.icns"
LOGO_PATH="${ROOT_DIR}/backend/static/brand-logo.png"

echo "[1/5] Installing PyInstaller and pywebview..."
python3 -m pip install --quiet pyinstaller pywebview

echo "[2/5] Generating macOS app icon (${ICNS_PATH})..."
rm -rf "${BUILD_DIR}" "${DIST_DIR}"
mkdir -p "${ICONSET_DIR}"
sips -z 16 16     "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_16x16.png" >/dev/null
sips -z 32 32     "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_16x16@2x.png" >/dev/null
sips -z 32 32     "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_32x32.png" >/dev/null
sips -z 64 64     "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_32x32@2x.png" >/dev/null
sips -z 128 128   "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_128x128.png" >/dev/null
sips -z 256 256   "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_128x128@2x.png" >/dev/null
sips -z 256 256   "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_256x256.png" >/dev/null
sips -z 512 512   "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_256x256@2x.png" >/dev/null
sips -z 512 512   "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_512x512.png" >/dev/null
sips -z 1024 1024 "${LOGO_PATH}" --out "${ICONSET_DIR}/icon_512x512@2x.png" >/dev/null
iconutil -c icns "${ICONSET_DIR}" -o "${ICNS_PATH}"

STATIONS_DB_PATH="${ROOT_DIR}/android/app/src/main/assets/stations.db"
if [ ! -f "${STATIONS_DB_PATH}" ]; then
  echo "Missing bundled stations.db at ${STATIONS_DB_PATH}" >&2
  exit 1
fi

echo "[3/5] Building SiadaICie.app (PyInstaller --onedir --windowed)..."
cd "${ROOT_DIR}"
python3 -m PyInstaller \
  --noconfirm \
  --clean \
  --onedir \
  --windowed \
  --name "SiadaICie" \
  --icon "${ICNS_PATH}" \
  --osx-bundle-identifier "pl.siadaicie.app" \
  --distpath "${DIST_DIR}" \
  --workpath "${BUILD_DIR}" \
  --specpath "${BUILD_DIR}" \
  --add-data "${ROOT_DIR}/backend/static:backend/static" \
  --add-data "${ROOT_DIR}/backend/app/db/schema.sql:backend/app/db" \
  --add-data "${STATIONS_DB_PATH}:backend/app/db" \
  --collect-data playwright \
  --collect-submodules backend.app \
  --collect-all webview \
  --exclude-module pytest \
  --exclude-module _pytest \
  --exclude-module PIL \
  --hidden-import uvicorn.logging \
  --hidden-import uvicorn.loops \
  --hidden-import uvicorn.loops.auto \
  --hidden-import uvicorn.protocols \
  --hidden-import uvicorn.protocols.http \
  --hidden-import uvicorn.protocols.http.auto \
  --hidden-import uvicorn.protocols.websockets \
  --hidden-import uvicorn.protocols.websockets.auto \
  --hidden-import uvicorn.lifespan \
  --hidden-import uvicorn.lifespan.on \
  "${ROOT_DIR}/desktop/siadaicie_desktop.py"

echo "[4/5] Applying ad-hoc codesign for Apple Silicon..."
codesign --force --deep --sign - "${DIST_DIR}/SiadaICie.app"

echo "[5/5] Creating PRZECZYTAJ_MNIE.txt and packaging SiadaICie-macOS-arm64.zip..."
PACKAGE_DIR="${DIST_DIR}/SiadaICie-macOS"
mkdir -p "${PACKAGE_DIR}"
mv "${DIST_DIR}/SiadaICie.app" "${PACKAGE_DIR}/SiadaICie.app"

cat <<'EOF' > "${PACKAGE_DIR}/PRZECZYTAJ_MNIE.txt"
SiadaICie dla macOS (Apple Silicon M1-M4)
=========================================

1. Przeciagnij aplikacje SiadaICie.app do folderu Aplikacje (Applications).
2. Aplikacja do skanowania miejsc korzysta z przegladarki Google Chrome (upewnij sie, ze masz zainstalowanego Chrome).
3. Przy pierwszym uruchomieniu macOS wyswietli standardowe ostrzezenie dla aplikacji spoza App Store.
   Aby ja otworzyc: wejdz w Ustawienia systemowe -> Prywatnosc i ochrona -> Otworz mimo to.

Przed uruchomieniem upewnij sie, ze paczka pochodzi wylacznie z oficjalnego repozytorium:
https://github.com/Anonpaweu/SiadaICie/releases
EOF

ZIP_PATH="${DIST_DIR}/SiadaICie-macOS-arm64.zip"
rm -f "${ZIP_PATH}"
ditto -c -k --sequesterRsrc --keepParent "${PACKAGE_DIR}" "${ZIP_PATH}"

echo "DONE!"
ls -lh "${ZIP_PATH}"
