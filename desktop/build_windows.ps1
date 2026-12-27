$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $PSScriptRoot
$VenvPython = Join-Path $RootDir "venv\Scripts\python.exe"
if (Test-Path $VenvPython) {
    $PythonExe = $VenvPython
} else {
    $cmd = Get-Command python -ErrorAction SilentlyContinue
    if (-not $cmd) {
        throw "Brak Pythona (ani venv\Scripts\python.exe, ani python w PATH)."
    }
    $PythonExe = $cmd.Source
}

Write-Host "[1/4] Sprawdzanie PyInstaller, pywebview i Pillow..."
& $PythonExe -m pip install --quiet pyinstaller pywebview pillow

Write-Host "[2/4] Generowanie ikony desktop/siadaicie.ico..."
$IconPath = Join-Path $PSScriptRoot "siadaicie.ico"
$LogoPath = Join-Path $RootDir "backend\static\brand-logo.png"
& $PythonExe -c "from PIL import Image; img = Image.open(r'$LogoPath').convert('RGBA'); img.save(r'$IconPath', format='ICO', sizes=[(256,256),(128,128),(64,64),(48,48),(32,32),(16,16)])"

Write-Host "[3/4] Budowanie SiadaICie.exe (PyInstaller --onedir --noconsole)..."
$BuildDir = Join-Path $PSScriptRoot "build"
$DistDir = Join-Path $PSScriptRoot "dist"
if (Test-Path $BuildDir) { Remove-Item -Recurse -Force $BuildDir }
if (Test-Path $DistDir) { Remove-Item -Recurse -Force $DistDir }

$StationsDbPath = Join-Path $RootDir "android\app\src\main\assets\stations.db"
if (-not (Test-Path $StationsDbPath)) {
    throw "Brak pre-seedowanej bazy stacji: $StationsDbPath"
}

Push-Location $RootDir
try {
    & $PythonExe -m PyInstaller `
        --noconfirm `
        --clean `
        --onedir `
        --noconsole `
        --name "SiadaICie" `
        --icon "$IconPath" `
        --distpath "$DistDir" `
        --workpath "$BuildDir" `
        --specpath "$BuildDir" `
        --add-data "$RootDir\backend\static;backend\static" `
        --add-data "$RootDir\backend\app\db\schema.sql;backend\app\db" `
        --add-data "$StationsDbPath;backend\app\db" `
        --collect-data playwright `
        --collect-submodules backend.app `
        --collect-all webview `
        --exclude-module pytest `
        --exclude-module _pytest `
        --exclude-module PIL `
        --hidden-import uvicorn.logging `
        --hidden-import uvicorn.loops `
        --hidden-import uvicorn.loops.auto `
        --hidden-import uvicorn.protocols `
        --hidden-import uvicorn.protocols.http `
        --hidden-import uvicorn.protocols.http.auto `
        --hidden-import uvicorn.protocols.websockets `
        --hidden-import uvicorn.protocols.websockets.auto `
        --hidden-import uvicorn.lifespan `
        --hidden-import uvicorn.lifespan.on `
        "$RootDir\desktop\siadaicie_desktop.py"
    if ($LASTEXITCODE -ne 0) { throw "PyInstaller zakonczyl sie bledem ($LASTEXITCODE)." }
} finally {
    Pop-Location
}

Write-Host "[4/4] Dodawanie PRZECZYTAJ_MNIE.txt i pakowanie SiadaICie-Windows.zip..."
$ReadmeTxt = @"
SiadaICie dla Windows (aplikacja przenosna / portable)
======================================================

1. Rozpakuj caly folder SiadaICie z archiwum ZIP w dowolne miejsce na dysku.
2. Uruchom plik SiadaICie.exe.

WAZNE - NIE USUWAJ I NIE PRZENOS FOLDERU _internal:
- Folder "_internal" musi zawsze znajdowac sie w tym samym katalogu obok pliku SiadaICie.exe.
- Jesli przeniesiesz sam plik SiadaICie.exe np. na Pulpit bez folderu "_internal", aplikacja nie uruchomi sie (blad Python DLL).
- Jesli chcesz miec ikone na Pulpicie: kliknij prawym przyciskiem myszy na SiadaICie.exe -> Pokaz wiecej opcji -> Wyslij do -> Pulpit (utworz skrot).

OSTRZEZENIE WINDOWS SMARTSCREEN:
- Projekt jest darmowy i open-source bez platnego certyfikatu podpisu kodu, wiec Windows moze wyswietlic standardowe ostrzezenie przy pierwszym uruchomieniu.
- Przed uruchomieniem upewnij sie, ze paczka pochodzi wylacznie z oficjalnego repozytorium:
  https://github.com/Anonpaweu/SiadaICie/releases
"@
Set-Content -Path (Join-Path $DistDir "SiadaICie\PRZECZYTAJ_MNIE.txt") -Value $ReadmeTxt -Encoding UTF8

$ZipPath = Join-Path $DistDir "SiadaICie-Windows.zip"
$zipped = $false
for ($attempt = 1; $attempt -le 5; $attempt++) {
    try {
        Start-Sleep -Seconds 2
        if (Test-Path $ZipPath) { Remove-Item -Force $ZipPath }
        Compress-Archive -Path (Join-Path $DistDir "SiadaICie") -DestinationPath $ZipPath -Force
        $zipped = $true
        break
    } catch {
        Write-Host "Ponawiam pakowanie (proba $attempt/5, plik chwilowo skanowany)..."
    }
}
if (-not $zipped) { throw "Nie udalo sie utworzyc $ZipPath." }

$ExeItem = Get-Item (Join-Path $DistDir "SiadaICie\SiadaICie.exe")
$ZipItem = Get-Item $ZipPath
Write-Host ""
Write-Host "GOTOWE!"
Write-Host ("  EXE: {0}" -f $ExeItem.FullName)
Write-Host ("  ZIP: {0} ({1:N1} MB)" -f $ZipItem.FullName, ($ZipItem.Length / 1MB))
