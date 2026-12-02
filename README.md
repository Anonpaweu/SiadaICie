<p align="center">
  <img src="docs/logo.jpg" alt="SiadaICie" width="160" />
</p>

<h1 align="center">SiadaICie</h1>

<p align="center">
  <em>Koniec z koczowaniem na korytarzu przy toalecie. Usiądź jak człowiek.</em>
</p>

<p align="center">
  <a href="https://siadaicie.pl/"><img src="https://img.shields.io/badge/Strona%20projektu-siadaicie.pl-1B3A6B?style=for-the-badge" alt="Oficjalna strona projektu SiadaICie" /></a>
  <a href="https://github.com/Anonpaweu/SiadaICie/releases"><img src="https://img.shields.io/badge/Pobierz%20APK-Android%2010%2B-3DDC84?style=for-the-badge&logo=android&logoColor=white" alt="Pobierz aplikację SiadaICie na Androida" /></a>
  <a href="https://github.com/Anonpaweu/SiadaICie/releases"><img src="https://img.shields.io/badge/Pobierz%20ZIP-Windows%2010%2F11-0078D6?style=for-the-badge&logo=windows&logoColor=white" alt="Pobierz aplikację SiadaICie na Windows" /></a>
  <a href="https://github.com/Anonpaweu/SiadaICie/releases"><img src="https://img.shields.io/badge/Pobierz%20ZIP-macOS%20Apple%20Silicon-222222?style=for-the-badge&logo=apple&logoColor=white" alt="Pobierz aplikację SiadaICie na macOS" /></a>
  <a href="https://buycoffee.to/anonpaweu"><img src="https://img.shields.io/badge/Buy%20me%20a%20coffee-buycoffee.to-f36f21?style=for-the-badge" alt="Pomogłem? Buy me a coffee" /></a>
</p>

<p align="center">
  <a href="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-web.yml"><img src="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-web.yml/badge.svg?branch=main" alt="Web CI" /></a>
  <a href="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-android.yml"><img src="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-android.yml/badge.svg?branch=main" alt="Android CI" /></a>
  <a href="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-windows.yml"><img src="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-windows.yml/badge.svg?branch=main" alt="Windows Build" /></a>
  <a href="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-macos.yml"><img src="https://github.com/Anonpaweu/SiadaICie/actions/workflows/ci-macos.yml/badge.svg?branch=main" alt="macOS Build" /></a>
  <a href="https://www.python.org/downloads/"><img src="https://img.shields.io/badge/python-3.12-blue.svg" alt="Python 3.12" /></a>
  <a href="https://fastapi.tiangolo.com"><img src="https://img.shields.io/badge/FastAPI-0.115+-009688.svg" alt="FastAPI" /></a>
  <a href="https://playwright.dev/python/"><img src="https://img.shields.io/badge/Playwright-Async-45ba4b.svg" alt="Playwright" /></a>
  <img src="https://img.shields.io/badge/Android-Kotlin%20%2F%20Jetpack%20Compose-3DDC84.svg" alt="Android Kotlin Jetpack Compose" />
  <img src="https://img.shields.io/badge/license-MIT-orange.svg" alt="License MIT" />
</p>

---

## Jak znaleźć wolne miejsce siedzące w przepełnionym pociągu PKP Intercity?

**SiadaICie** to darmowa aplikacja (na Androida oraz PC Web), która znajduje wolne miejsca siedzące w przepełnionych pociągach PKP Intercity (IC, TLK, EIC, EIP), nawet gdy system e-IC pokazuje brak miejsc na całą trasę. Aplikacja sprawdza schematy wagonów odcinek po odcinku i układa przejazd z przesiadką między wolnymi fotelami w tym samym pociągu albo wskazuje niezarezerwowane miejsca w trakcie jazdy z biletem bez gwarancji.

---

## Pobierz gotową aplikację (Android, Windows, macOS)

### Android (10+ / API 29+)
1. Pobierz najnowszy plik `.apk` wyłącznie z oficjalnej strony **[GitHub Releases](https://github.com/Anonpaweu/SiadaICie/releases)** tego repozytorium.
2. Otwórz pobrany plik z powiadomienia lub folderu Pobrane. Ponieważ aplikacja pochodzi spoza Google Play, Android i Play Protect wyświetlą standardowe ostrzeżenie — przed potwierdzeniem instalacji upewnij się, że plik pochodzi z adresu `github.com/Anonpaweu/SiadaICie` (kod źródłowy projektu jest w pełni jawny).

### Windows (10/11 — przenośna paczka ZIP, bez instalowania Pythona)
1. Pobierz `SiadaICie-Windows.zip` z **[GitHub Releases](https://github.com/Anonpaweu/SiadaICie/releases)** (aplikacja korzysta z wbudowanego w Windows Microsoft Edge).
2. Rozpakuj **cały folder** i uruchom `SiadaICie.exe`. Nie usuwaj ani nie przenoś samego pliku `.exe` bez sąsiedniego folderu `_internal` (jeśli chcesz ikonę na pulpicie, utwórz skrót).
3. Przy pierwszym uruchomieniu niepodpisanej aplikacji open-source Windows SmartScreen może wyświetlić standardowe ostrzeżenie — przed potwierdzeniem upewnij się, że paczka pochodzi z oficjalnego repozytorium powyżej.

### macOS (Apple Silicon M1–M4 — paczka ZIP, bez instalowania Pythona)
1. Pobierz `SiadaICie-macOS-arm64.zip` z **[GitHub Releases](https://github.com/Anonpaweu/SiadaICie/releases)** (do skanowania miejsc aplikacja wymaga zainstalowanego Google Chrome).
2. Rozpakuj archiwum i przeciągnij `SiadaICie.app` do folderu **Aplikacje**.
3. Przy pierwszym uruchomieniu aplikacji spoza App Store macOS wyświetli ostrzeżenie — wejdź w **Ustawienia systemowe -> Prywatność i ochrona -> Otwórz mimo to** (przed potwierdzeniem upewnij się, że paczka pochodzi z oficjalnego repozytorium powyżej).

### Demo działania (e-IC pokazuje brak miejsc -> SiadaICie znajduje fotele i siatkę miejsc)

https://github.com/user-attachments/assets/398321dd-2f49-4fc7-af03-6585f12016a5

---

## O co w tym chodzi? (prosty przykład z życia)

Znasz to uczucie? Jest niedzielne popołudnie, koniec długiego weekendu albo święta. Chcesz kupić bilet na pociąg przez pół Polski (np. z Warszawy do Wrocławia przez Koluszki, Piotrków, Częstochowę i Opole). Wchodzisz do e-IC, a tam komunikat: **„Brak wolnych miejsc do siedzenia”**.

**Kolej to nie samolot.** Pociąg zatrzymuje się po drodze na kilkunastu stacjach, więc ludzie nieustannie wsiadają i wysiadają:
- Ktoś wysiada w Koluszkach — jego fotel zwalnia się na resztę trasy.
- Ktoś inny wsiada dopiero w Opolu — do Opola to miejsce stoi puste.

System kolejowy przy próbie zakupu biletu na **całą relację** mówi „nie ma miejsc”, bo żaden pojedynczy fotel nie jest wolny od stacji początkowej do samego końca. Wystarczy kupić **dwa lub trzy bilety cząstkowe** na kolejne odcinki i w trakcie podróży przesiąść się na inny wolny fotel — i całą trasę pokonujesz wygodnie na siedząco.

**Jeszcze prostsza analogia:** chcesz jechać ze stacji **A** do **Z**. Akurat między przystankami **G** i **H** (jeden 20-minutowy odcinek w środku trasy) wsiada duża grupa i zajmuje wszystkie fotele w całym pociągu. System PKP IC powie Ci wtedy krótko: *„brak gwarancji miejsca siedzącego na całą trasę A–Z”* i w ogóle nie podpowie alternatywy — choć w praktyce od **A do G** możesz jechać na siedząco, na tym jednym odcinku **G–H** postać 20 minut, a od **H do Z** znów usiąść na gwarantowanym miejscu. SiadaICie wyłapuje dokładnie takie sytuacje.

### Jak znaleźć wolne miejsce w pociągu PKP Intercity z biletem bez gwarancji miejsca?

**Jadąc pociągiem PKP Intercity z biletem bez gwarancji miejsca, możesz w aplikacji SiadaICie sprawdzić aktualnie niezarezerwowane fotele na pozostałej części trasy.** Wystarczy rozwinąć przystanki swojego pociągu, wskazać najbliższą stację przed sobą i uruchomić skan. SiadaICie odczyta bieżący stan rezerwacji w systemie PKP IC i pokaże na siatce miejsc, w którym wagonie oraz na których numerach nikt nie ma wykupionej miejscówki (system widzi oczywiście brak rezerwacji, a nie to, czy fizycznie nie usiadł tam już ktoś inny bez miejscówki — ale i tak oszczędza sporo bezsensownego chodzenia po składzie).

---

## Jak korzystać z SiadaICie?

Wyszukanie wolnych miejsc siedzących w pociągu PKP Intercity z pomocą SiadaICie zajmuje cztery kroki:

1. **Wpisz stację odjazdu i docelową** — np. *Wrocław Główny* -> *Warszawa Centralna* (autouzupełnianie podpowie oficjalne nazwy stacji).
2. **Wybierz datę, opcjonalnie minimalną godzinę odjazdu, klasę (2 lub 1) oraz filtry miejsc** (domyślnie aktywne są zwykłe fotele i Strefa ciszy; dodatkowe kategorie, jak np. miejsce z rowerem, możesz włączyć w filtrach).
3. **Wyszukaj połączenia i kliknij „Skanuj”** — możesz zminimalizować aplikację na telefonie, skanowanie działa w tle i powiadomi Cię po zakończeniu.
4. **Wybierz najwygodniejszy wariant podróży** (np. *Zbalansowany* lub *Minimum przesiadek*), obejrzyj siatkę wolnych miejsc i kup wskazane bilety cząstkowe bezpośrednio przez linki do oficjalnego e-IC.

---

## Co potrafi SiadaICie?

- **Działa na Androidzie (w tle) oraz na komputerze (PC Web):** na telefonie ma wbudowaną bazę stacji offline, historię **3 ostatnich analiz (wygasających po 1 godzinie)**, jasny/ciemny motyw i powiadomienia po zakończeniu skanu.
- **Skanuje sprytnie i szybko:** najpierw sprawdza całą trasę w trybie **Fast-Path** (jeśli jest choć jedno wolne miejsce na 100% drogi, wynik wraca od razu — z opcją ręcznego wymuszenia pełnego skanowania wszystkich odcinków), a przy pełnym skanie pobiera schematy bezpośrednio przez API GRM.
- **Ogarnia pociągi bez schematu wagonów (np. IC Orzeszkowa):** automatycznie rozpoznaje składy bez graficznej mapki miejsc i bez blokowania biletów wyznacza najdłuższe odcinki z gwarantowanym miejscem siedzącym.
- **Uczciwie rozróżnia statusy e-IC i filtry miejsc:** pokazuje zwykłe fotele i Strefę ciszy w pierwszej kolejności, podpowiada, gdy włączenie filtra *Rower* ratuje przed staniem, wypisuje dokładne typy dostępnych miejsc specjalnych w nawiasie (np. *Senior*, *Kobieta w ciąży*), informuje, gdy bilety zostały tylko w 1. klasie i przekreśla przejechane już dziś przystanki.
- **Interaktywna siatka wolnych miejsc i plan zakupu:** przejrzysta oś czasu z linkami do e-IC oraz siatka wszystkich wagonów i miejsc na każdym odcinku (z pomarańczowym oznaczeniem miejsc specjalnych).
- **Radar nocnej przerwy serwisowej:** ostrzega o codziennym oknie konserwacyjnym systemów kolejowych (**23:45 – 00:30**, a na przełomie miesięcy do **01:00**).

---

## Najczęstsze pytania (FAQ)

### Dlaczego PKP Intercity pokazuje brak miejsc siedzących, skoro po drodze są wolne fotele?

System rezerwacyjny PKP Intercity (e-IC) przy zakupie jednego biletu na całą relację szuka pojedynczego fotela wolnego bez przerwy od stacji początkowej do końcowej. Gdy każdy fotel w pociągu jest zajęty choćby na jednym krótkim odcinku w środku trasy, e-IC oferuje wyłącznie bilet bez gwarancji miejsca — nawet jeśli po podzieleniu podróży na dwa bilety cząstkowe można przejechać całą trasę na siedząco z jedną przesiadką wewnątrz pociągu.

### Czy SiadaICie działa dla pociągów bez graficznego schematu wagonów (np. IC Orzeszkowa)?

Tak — SiadaICie obsługuje również pociągi PKP Intercity bez graficznej mapki miejsc w e-IC, takie jak popularny IC Orzeszkowa. Aplikacja automatycznie przełącza się w tryb odcinkowy, sprawdza dostępność bez blokowania biletów i wyznacza najdłuższe fragmenty trasy z gwarantowanym miejscem siedzącym przydzielanym automatycznie przez e-IC.

### Czy SiadaICie jest darmowe i czy samo rezerwuje lub blokuje bilety?

SiadaICie jest w pełni darmowym projektem open-source (licencja MIT) dostępnym na Androida (APK z GitHub Releases) oraz na PC Web. Aplikacja działa wyłącznie w trybie odczytu (read-only) — nie kupuje biletów, nie blokuje miejsc w systemie przewoźnika i po zakończeniu analizy odsyła bezpośrednio do oficjalnego serwisu e-IC.

### Dlaczego nie da się przeskanować samego odcinka Warszawa Zachodnia – Warszawa Centralna?

PKP Intercity w systemie e-IC nie prowadzi sprzedaży biletów na krótkie przejazdy wewnątrz tej samej aglomeracji (np. Warszawa Zachodnia – Warszawa Centralna lub Gdańsk Wrzeszcz – Gdańsk Główny). Na dłuższych trasach SiadaICie automatycznie łączy taki graniczny odcinek z sąsiednią stacją, a przy pojedynczym skanie wewnątrz aglomeracji informuje o ograniczeniu sprzedaży.

---

## Dla programistów (uruchomienie z kodu, architektura i testy)

<details>
<summary><strong>Uruchomienie wersji PC Web z kodu źródłowego (FastAPI + Playwright)</strong></summary>

### Wymagania
- **Python 3.10+** (zalecany Python 3.12)
- Przeglądarka Chromium dla Playwrighta

### Instalacja i start
```bash
git clone https://github.com/Anonpaweu/SiadaICie.git
cd SiadaICie

python -m venv venv
# Windows (PowerShell): .\venv\Scripts\Activate.ps1
# Windows (CMD):        .\venv\Scripts\activate.bat
# Linux / macOS:        source venv/bin/activate

pip install -r backend/requirements.txt
playwright install chromium
```

Uruchomienie:
- **Windows:** kliknij dwukrotnie `start_server.bat`.
- **Z konsoli:** `python -m uvicorn backend.app.main:app --host 127.0.0.1 --port 8000`

Przy pierwszym uruchomieniu serwer automatycznie utworzy bazę SQLite i przygotuje słownik oficjalnych stacji. Interfejs otwiera się pod adresem **[http://localhost:8000](http://localhost:8000)**.

</details>

<details>
<summary><strong>Budowanie aplikacji Android (APK) i Windows (.exe) z kodu</strong></summary>

### Android (APK)
```bash
cd android
./gradlew testDebugUnitTest assembleRelease
```

Wymagany JDK 17 oraz Android SDK. Na Windowsie do szybkiego wgrania zbudowanej aktualizacji na telefon przez ADB służy skrypt `android/install_on_android.bat` (zachowuje historię i ustawienia bez odinstalowywania poprzedniej wersji).

### Windows (`SiadaICie.exe` + `SiadaICie-Windows.zip`)
```powershell
powershell -ExecutionPolicy Bypass -File desktop\build_windows.ps1
```

Skrypt generuje ikonę, buduje przenośną paczkę PyInstallerem (`--onedir --noconsole` z natywnym oknem WebView2 przez `pywebview`) i pakuje `desktop/dist/SiadaICie-Windows.zip`.

</details>

<details>
<summary><strong>Architektura projektu i uruchamianie testów</strong></summary>

```text
SiadaICie/ (monorepo na gałęzi main)
├── backend/                     # Silnik PC Web + aplikacja desktopowa (FastAPI + Playwright)
│   ├── app/
│   │   ├── engine/              # Parsowanie dostępności, profile wag i topologia pociągu
│   │   ├── optimizer/           # Solwer grafowy DAG + Programowanie Dynamiczne
│   │   ├── scraper/             # Playwright scraper + parser SVG GRM + radar błędów
│   │   ├── db/                  # Baza SQLite (auto-inicjalizacja i seed stacji przy starcie)
│   │   ├── models/              # Schematy Pydantic i modele domenowe
│   │   └── main.py              # Aplikacja FastAPI (REST API + /api/v1/recompute)
│   ├── static/
│   │   └── index.html           # Interfejs Web (Tailwind CSS, Vanilla JS)
│   ├── tests/                   # Zestaw testów jednostkowych i integracyjnych (pytest)
│   └── requirements.txt         # Zależności Pythona
├── desktop/                     # Przenośna aplikacja desktopowa (Windows .exe / macOS .app)
│   ├── siadaicie_desktop.py     # Launcher (lokalny serwer + natywne okno WebView2 / Cocoa)
│   ├── build_windows.ps1        # Skrypt budowania paczki Windows (PyInstaller + ZIP)
│   ├── build_macos.sh           # Skrypt budowania paczki macOS arm64 (PyInstaller + ZIP)
│   └── siadaicie.ico            # Ikona aplikacji Windows
├── android/                     # Natywna aplikacja Android (Kotlin + Jetpack Compose)
│   ├── app/src/main/java/pl/siadaicie/app/
│   │   ├── data/                # Baza stacji offline (stations.db) + historia 3 skanów (1h TTL)
│   │   ├── optimizer/           # Solwer DAG w Kotlinie z hierarchią priorytetów miejsc
│   │   ├── scraper/             # Skaner WebView + bezpośrednie zapytania GRM API
│   │   ├── service/             # ScanForegroundService (skanowanie w tle)
│   │   └── ui/                  # Ekrany Compose (Wyszukiwanie, Filtry, Wyniki, Ustawienia)
│   └── install_on_android.bat   # Skrypt aktualizacji APK przez ADB
├── docs/                        # Strona projektu (GitHub Pages)
│   ├── index.html               # Landing page z interaktywnym symulatorem i podglądem
│   ├── demo.mp4                 # Nagranie prawdziwego skanu z aplikacji
│   ├── screen-*.jpg             # Zrzuty ekranu aplikacji Android
│   ├── sitemap.xml / robots.txt # Konfiguracja indeksowania SEO/AIO
│   └── logo.jpg                 # Logo projektu
├── .github/workflows/           # GitHub Actions (Web CI + Android CI na main)
├── start_server.bat             # Launcher serwera PC Web dla systemu Windows
└── README.md
```

Testy:
- **PC Web / Backend:** `pytest backend/tests/ -v`
- **Android (JUnit):** `cd android && .\gradlew.bat testDebugUnitTest`

</details>

---

## Wsparcie projektu

Jeśli aplikacja pomogła Ci uniknąć stania na korytarzu — **Pomogłem? [Buy me a coffee (BLIK / karta)](https://buycoffee.to/anonpaweu)**.

---

## Zastrzeżenie prawne (Disclaimer)

Projekt ma charakter wyłącznie edukacyjny, badawczy i hobbystyczny. Program służy do wspomagania planowania podróży i **nie dokonuje zakupu biletów ani nie rezerwuje miejsc na stałe** (działa w trybie odczytu / read-only). Projekt nie jest w żaden sposób powiązany z żadnym przewoźnikiem kolejowym. Wszelkie znaki towarowe, nazwy oraz fragmenty interfejsu aplikacji PKP Intercity widoczne na nagraniu demonstracyjnym należą do PKP Intercity S.A. i zostały użyte wyłącznie w celach informacyjnych i poglądowych.
