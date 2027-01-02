(function () {
  // Prevent misleading browser PWA install banner on static pages
  window.addEventListener('beforeinstallprompt', (e) => {
    e.preventDefault();
  });

  // 1. Theme toggle synced with homepage localStorage key
  const html = document.documentElement;
  const saved = localStorage.getItem('siadaicie_theme');
  if (saved === 'light' || saved === 'dark') {
    html.setAttribute('data-theme', saved);
  }
  const themeBtn = document.getElementById('themeToggle');
  if (themeBtn) {
    themeBtn.addEventListener('click', () => {
      const next = html.getAttribute('data-theme') === 'dark' ? 'light' : 'dark';
      html.setAttribute('data-theme', next);
      localStorage.setItem('siadaicie_theme', next);
    });
  }

  // 2. Resolve latest dated Android APK (SiadaICie_Android_DDMMYYYY.apk) with safe Releases fallback
  const apkLinks = document.querySelectorAll('.js-apk-link');
  const verBadges = document.querySelectorAll('.js-apk-ver');
  if (apkLinks.length) {
    const CACHE_KEY = 'siadaicie_latest_apk_v1';
    const CACHE_TTL_MS = 15 * 60 * 1000;
    const ALLOWED_PREFIX = 'https://github.com/Anonpaweu/SiadaICie/releases/download/';

    const applyApk = (url, tag) => {
      if (typeof url === 'string' && url.startsWith(ALLOWED_PREFIX)) {
        apkLinks.forEach((a) => a.setAttribute('href', url));
      }
      if (typeof tag === 'string' && /^v?\d+\.\d+/.test(tag)) {
        verBadges.forEach((el) => {
          el.textContent = '\u00b7 ' + tag;
        });
      }
    };

    let usedCache = false;
    try {
      const raw = sessionStorage.getItem(CACHE_KEY);
      if (raw) {
        const parsed = JSON.parse(raw);
        if (parsed && parsed.ts && (Date.now() - parsed.ts) < CACHE_TTL_MS && parsed.url) {
          applyApk(parsed.url, parsed.tag);
          usedCache = true;
        }
      }
    } catch (_) {}

    if (!usedCache) {
      fetch('https://api.github.com/repos/Anonpaweu/SiadaICie/releases/latest', {
        headers: { Accept: 'application/vnd.github+json' }
      })
        .then((r) => (r.ok ? r.json() : null))
        .then((rel) => {
          if (!rel || !Array.isArray(rel.assets)) return;
          const apk =
            rel.assets.find((a) => a && typeof a.name === 'string' && /^SiadaICie_Android_.*\.apk$/i.test(a.name)) ||
            rel.assets.find((a) => a && typeof a.name === 'string' && /\.apk$/i.test(a.name));
          if (!apk || typeof apk.browser_download_url !== 'string') return;
          const tag = typeof rel.tag_name === 'string' ? rel.tag_name : '';
          applyApk(apk.browser_download_url, tag);
          try {
            sessionStorage.setItem(CACHE_KEY, JSON.stringify({ url: apk.browser_download_url, tag, ts: Date.now() }));
          } catch (_) {}
        })
        .catch(() => {});
    }
  }

  // 3. Per-route interactive matrix simulator
  const simRoot = document.getElementById('routeSim');
  if (simRoot) {
    let cfg = null;
    try {
      cfg = JSON.parse(simRoot.getAttribute('data-route-sim') || 'null');
    } catch (_) {}

    if (cfg && Array.isArray(cfg.stops) && cfg.stops.length >= 3) {
      const stops = cfg.stops;
      const shorts = Array.isArray(cfg.shorts) && cfg.shorts.length === stops.length
        ? cfg.shorts
        : stops.map((s) => s.slice(0, 4) + '.');
      const legs = stops.length - 1;
      const splitIdx = Math.max(1, Math.floor(legs / 2)); // transfer after leg splitIdx-1 (at stops[splitIdx])
      const bottleneckIdx = Math.min(legs - 1, Math.max(1, Math.floor(legs / 2)));

      const matrixHeader = simRoot.querySelector('#simHeader');
      const matrixInner = simRoot.querySelector('.matrix-inner');
      const matrixEl = simRoot.querySelector('#simMatrix');
      const verdictEl = simRoot.querySelector('#simVerdict');
      const trackFill = simRoot.querySelector('#trackFill');
      const tabs = simRoot.querySelectorAll('#simTabs button');

      if (matrixInner) {
        matrixInner.style.setProperty('--sim-cols', String(legs));
        if (legs <= 4) matrixInner.classList.add('cols-4');
      }

      if (matrixHeader) {
        let headerHtml = '<div>Wagon i fotel</div>';
        for (let i = 0; i < legs; i++) {
          headerHtml +=
            '<div>' +
            '<span class="st-full">' + stops[i] + '<br />&rarr; ' + stops[i + 1] + '</span>' +
            '<span class="st-short">' + shorts[i] + '<br />&rarr; ' + shorts[i + 1] + '</span>' +
            '</div>';
        }
        matrixHeader.innerHTML = headerHtml;
      }

      const makeRow = (seat, fn) => ({
        seat,
        cells: Array.from({ length: legs }, (_, i) => fn(i))
      });

      const routeLabel = cfg.label || (stops[0] + ' \u2013 ' + stops[stops.length - 1]);
      const transferStop = stops[splitIdx];
      const bnFrom = stops[bottleneckIdx];
      const bnTo = stops[bottleneckIdx + 1];

      const scenarios = {
        siadaicie: {
          trackStyle: '',
          trackClass: 'track-fill',
          rows: [
            makeRow('Wagon 5, m. 42', (i) =>
              i < splitIdx ? { cls: 'cell-picked', txt: 'Bilet 1' } : { cls: 'cell-busy', txt: 'Zaj\u0119te' }
            ),
            makeRow('Wagon 5, m. 48', (i) =>
              i >= splitIdx
                ? { cls: 'cell-picked', txt: 'Bilet 2' }
                : i === splitIdx - 1
                  ? { cls: 'cell-free', txt: 'Wolne' }
                  : { cls: 'cell-busy', txt: 'Zaj\u0119te' }
            ),
            makeRow('Wagon 6, m. 21', (i) =>
              i === 0 || i === legs - 1 ? { cls: 'cell-free', txt: 'Wolne' } : { cls: 'cell-busy', txt: 'Zaj\u0119te' }
            )
          ],
          verdictHtml:
            '<strong>Plan SiadaICie: 100% trasy ' + routeLabel + ' na siedz\u0105co.</strong> ' +
            'Na stacji <strong>' + transferStop + '</strong> przesiadasz si\u0119 w tym samym wagonie z fotela 42 na 48 (2 bilety cz\u0105stkowe).'
        },
        eic: {
          trackStyle: '',
          trackClass: 'track-fill is-bad',
          rows: [
            makeRow('Wagon 5, m. 42', (i) =>
              i < splitIdx ? { cls: 'cell-free', txt: 'Wolne' } : { cls: 'cell-blocked', txt: 'Zaj\u0119te' }
            ),
            makeRow('Wagon 5, m. 48', (i) =>
              i >= splitIdx ? { cls: 'cell-free', txt: 'Wolne' } : { cls: 'cell-blocked', txt: 'Zaj\u0119te' }
            ),
            makeRow('Wagon 6, m. 21', (i) =>
              i === 0 || i === legs - 1 ? { cls: 'cell-free', txt: 'Wolne' } : { cls: 'cell-blocked', txt: 'Zaj\u0119te' }
            )
          ],
          verdictHtml:
            '<strong>Zwyk\u0142e e-IC: brak wolnych miejsc siedz\u0105cych.</strong> ' +
            '\u017baden pojedynczy fotel nie jest wolny na wszystkich odcinkach trasy ' + routeLabel + ', wi\u0119c system blokuje zakup miejsc\u00f3wki.'
        },
        bottleneck: {
          trackStyle:
            'linear-gradient(90deg, var(--seat-free) 0% ' +
            ((bottleneckIdx / legs) * 100).toFixed(1) +
            '%, var(--seat-corridor) ' +
            ((bottleneckIdx / legs) * 100).toFixed(1) +
            '% ' +
            (((bottleneckIdx + 1) / legs) * 100).toFixed(1) +
            '%, var(--seat-free) ' +
            (((bottleneckIdx + 1) / legs) * 100).toFixed(1) +
            '% 100%)',
          trackClass: 'track-fill',
          rows: [
            makeRow('Wagon 5, m. 42', (i) =>
              i === bottleneckIdx ? { cls: 'cell-busy', txt: 'Zaj\u0119te' } : { cls: 'cell-picked', txt: 'Siedzisz' }
            ),
            makeRow('Wagon 5, m. 48', (i) =>
              i === bottleneckIdx
                ? { cls: 'cell-busy', txt: 'Zaj\u0119te' }
                : i === 0 || i === legs - 1
                  ? { cls: 'cell-free', txt: 'Wolne' }
                  : { cls: 'cell-busy', txt: 'Zaj\u0119te' }
            ),
            makeRow('Korytarz (1 odc.)', (i) =>
              i === bottleneckIdx ? { cls: 'cell-corridor', txt: 'Stoisz' } : { cls: 'cell-busy', txt: '' }
            )
          ],
          verdictHtml:
            '<strong>T\u0142ok tylko na 1 odcinku (' + bnFrom + ' \u2192 ' + bnTo + ').</strong> ' +
            'Zamiast sta\u0107 ca\u0142\u0105 podr\u00f3\u017c, SiadaICie znajduje wolny fotel przed i po tym fragmencie trasy.'
        }
      };

      const render = (mode) => {
        const sc = scenarios[mode];
        if (!sc) return;
        if (trackFill) {
          trackFill.className = sc.trackClass;
          trackFill.style.background = sc.trackStyle;
        }
        if (matrixEl) {
          matrixEl.innerHTML = sc.rows
            .map(
              (r) =>
                '<div class="matrix-row">' +
                '<div class="seat-name">' + r.seat + '</div>' +
                r.cells.map((c) => '<div class="seat-cell ' + c.cls + '">' + c.txt + '</div>').join('') +
                '</div>'
            )
            .join('');
        }
        if (verdictEl) {
          verdictEl.innerHTML = sc.verdictHtml;
        }
      };

      tabs.forEach((btn) => {
        btn.addEventListener('click', () => {
          tabs.forEach((t) => t.setAttribute('aria-selected', t === btn ? 'true' : 'false'));
          render(btn.getAttribute('data-mode'));
        });
      });

      render('siadaicie');
    }
  }

  // 4. Screenshot click-to-zoom lightbox
  const box = document.getElementById('lightbox');
  const boxImg = document.getElementById('lightboxImg');
  const closeBtn = document.getElementById('lightboxClose');
  if (box && boxImg) {
    const close = () => {
      box.classList.remove('open');
      boxImg.src = '';
      document.body.style.overflow = '';
    };
    document.querySelectorAll('.screen-shot').forEach((el) => {
      el.addEventListener('click', () => {
        boxImg.src = el.getAttribute('src') || '';
        boxImg.alt = el.getAttribute('alt') || '';
        box.classList.add('open');
        document.body.style.overflow = 'hidden';
      });
    });
    box.addEventListener('click', (e) => {
      if (e.target === box) close();
    });
    if (closeBtn) closeBtn.addEventListener('click', close);
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && box.classList.contains('open')) close();
    });
  }
  // 5. Interactive UIC 580 seat number checker (on miejsca-w-pociagu guide)
  const uicRoot = document.getElementById('uicChecker');
  if (uicRoot) {
    const input = uicRoot.querySelector('#uicSeatInput');
    const modeBtns = uicRoot.querySelectorAll('#uicModeTabs button');
    const grid = uicRoot.querySelector('#uicGrid');
    const resultEl = uicRoot.querySelector('#uicResult');
    let uicMode = 6; // 6 or 8 seats per compartment

    const posLabel = (d) => {
      if (d === 5 || d === 6) return 'Okno';
      if (d === 1 || d === 2) return 'Korytarz';
      return 'Środek';
    };

    const facingDigit = (d) => (d % 2 === 1 ? d + 1 : d - 1);

    const setMode = (m) => {
      uicMode = m;
      modeBtns.forEach((b) => b.setAttribute('aria-selected', Number(b.dataset.seats) === m ? 'true' : 'false'));
    };

    const renderUic = () => {
      const raw = parseInt(String(input.value || '').trim(), 10);
      if (!Number.isFinite(raw) || raw < 11 || raw > 128) {
        if (grid) grid.innerHTML = '';
        resultEl.innerHTML = 'Wpisz numer miejsca od <strong>11</strong> do <strong>128</strong> (np. <strong>55</strong>, <strong>31</strong>, <strong>68</strong>).';
        return;
      }

      const comp = Math.floor(raw / 10);
      const digit = raw % 10;

      if (digit === 0 || digit === 9) {
        if (grid) grid.innerHTML = '';
        resultEl.innerHTML =
          '<strong>Miejsce ' + raw + ':</strong> w standardowych wagonach przedziałowych UIC 580 nie występują końcówki <strong>0</strong> ani <strong>9</strong>. Taki numer oznacza zwykle <strong>wagon bezprzedziałowy</strong> (np. Dart, Flirt, Pendolino lub zmodernizowany IC) — dokładny układ sprawdzisz w podglądzie wagonu w SiadaICie.';
        return;
      }

      if ((digit === 7 || digit === 8) && uicMode === 6) {
        setMode(8);
      }

      const topRow = uicMode === 8 ? [5, 7, 3, 1] : [5, 3, 1];
      const botRow = uicMode === 8 ? [6, 8, 4, 2] : [6, 4, 2];
      const faceD = facingDigit(digit);
      const faceNum = comp * 10 + faceD;

      grid.style.setProperty('--uic-cols', String(topRow.length));
      const seatBtn = (d) => {
        const num = comp * 10 + d;
        const cls = d === digit ? 'uic-seat is-active' : (d === faceD ? 'uic-seat is-facing' : 'uic-seat');
        return (
          '<button type="button" class="' + cls + '" data-seat-num="' + num + '">' +
          '<span>' + num + '</span><small>' + posLabel(d) + '</small></button>'
        );
      };

      grid.innerHTML =
        topRow.map(seatBtn).join('') +
        '<div class="uic-aisle">stolik / przestrzeń na nogi (miejsca naprzeciwko siebie)</div>' +
        botRow.map(seatBtn).join('');

      const where =
        digit === 5 || digit === 6
          ? 'przy oknie'
          : digit === 1 || digit === 2
            ? 'przy drzwiach (od korytarza)'
            : 'środkowe';

      resultEl.innerHTML =
        '<strong>Miejsce ' + raw + ' (przedział nr ' + comp + '):</strong> fotel <strong>' + where + '</strong>. ' +
        'Naprzeciwko znajduje się miejsce <strong>' + faceNum + '</strong> (oznaczone zieloną ramką).';
    };

    input.addEventListener('input', renderUic);
    modeBtns.forEach((b) => {
      b.addEventListener('click', () => {
        const next = Number(b.dataset.seats);
        setMode(next);
        const cur = parseInt(String(input.value || ''), 10);
        if (next === 6 && Number.isFinite(cur) && (cur % 10 === 7 || cur % 10 === 8)) {
          input.value = String(Math.floor(cur / 10) * 10 + 5);
        }
        renderUic();
      });
    });
    grid.addEventListener('click', (e) => {
      const btn = e.target.closest('button[data-seat-num]');
      if (!btn) return;
      input.value = btn.dataset.seatNum;
      renderUic();
    });
    renderUic();
  }
})();
