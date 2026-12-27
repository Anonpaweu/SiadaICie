"""Comprehensive v1.2.0 unit tests covering K2, S1, K6, K4, K5, S2, and S3."""
import asyncio
import sqlite3
from pathlib import Path
from unittest.mock import AsyncMock, MagicMock, patch

import pytest
from fastapi.testclient import TestClient

from backend.app import main as main_mod
from backend.app.db.database import (
    ensure_stations_seeded,
    get_connection,
    get_user_logs_dir,
    seed_stations_from_bundled_db,
)
from backend.app.db.seed_stations import FALLBACK_STATIONS
from backend.app.main import app
from backend.app.models.domain import (
    FullTrainAvailabilityMap,
    OptimizationProfile,
    SeatFilterPrefs,
    SegmentAvailabilityMap,
)
from backend.app.models.schemas import AnalyzeResponse, StepResponse, StrategyResponse
from backend.app.optimizer.solver import (
    OptimizerConfig,
    SeatMeta,
    solve_group_strategies,
    solve_top_strategies,
)
from backend.app.scraper import ebilet_seat_scraper, grm_parser, non_grm_scanner
from backend.app.scraper.ebilet_seat_scraper import (
    DEBUG_SNAPSHOTS_DIR,
    LAST_SCAN_FILE,
    LiveTrainScanner,
    get_browser_instance,
)
from backend.app.scraper.grm_parser import (
    TAG_AISLE,
    TAG_BIKE,
    TAG_ELDERLY,
    TAG_WINDOW,
    _pkp_compartment_neighbors,
    build_eic_search_url,
    extract_sklad_composition,
    get_eic_app_version,
    select_grm_target_wagons,
    synthesize_fallback_wagon_layout,
    update_eic_app_version,
)
from backend.app.scraper.ic_client import GraphicReservationUnavailableError
from backend.app.scraper.non_grm_scanner import (
    _format_dep_datetime,
    batch_check_sprawdz_ceny_lite,
    check_grm_available,
    parse_sprawdz_ceny_entry,
    plan_non_grm_legs,
    scan_non_grm_train,
)
from backend.app.scraper.route_resolver import StationStop
from backend.app.scraper.schedule_scraper import parse_hafas_delay_minutes

client = TestClient(app)


@pytest.fixture(autouse=True)
def _mock_grm_available_true(monkeypatch):
    monkeypatch.setattr(main_mod, "check_grm_available", lambda *a, **kw: True)


# ---------------------------------------------------------------------------
# 1. K2: Stations DB, 8 corrected EVA codes, bundled offline seed, logs dir
# ---------------------------------------------------------------------------

def test_fallback_stations_8_corrected_eva_codes_match_android_assets():
    expected = {
        "Koluszki": "5100024",
        "Częstochowa": "5100007",
        "Częstochowa Stradom": "5100235",
        "Piotrków Trybunalski": "5100190",
        "Radomsko": "5100088",
        "Skierniewice": "5100294",
        "Łódź Widzew": "5101974",
        "Łódź Kaliska": "5100039",
    }
    by_name = {s["name"]: s["eva_code"] for s in FALLBACK_STATIONS}
    for name, eva in expected.items():
        assert by_name.get(name) == eva, f"Expected {name} -> {eva}, got {by_name.get(name)}"

    # Cross-verify EVERY entry in FALLBACK_STATIONS against tracked android assets stations.db
    assets_db = Path(__file__).resolve().parents[2] / "android" / "app" / "src" / "main" / "assets" / "stations.db"
    assert assets_db.exists()
    conn = sqlite3.connect(str(assets_db))
    try:
        rows = dict(conn.execute("SELECT name, eva_code FROM stations").fetchall())
    finally:
        conn.close()
    for st in FALLBACK_STATIONS:
        assert rows.get(st["name"]) == st["eva_code"], (
            f"FALLBACK_STATIONS mismatch for {st['name']}: {st['eva_code']} != {rows.get(st['name'])}"
        )


def test_offline_bundled_stations_seed_populates_1050_stations_with_ic_id(tmp_path):
    db_file = str(tmp_path / "offline_fresh.db")
    count = ensure_stations_seeded(db_path=db_file, allow_network=False)
    assert count >= 1000
    conn = get_connection(db_file)
    try:
        total, with_epa = conn.execute(
            "SELECT COUNT(*), SUM(CASE WHEN ic_id IS NOT NULL AND trim(ic_id) != '' THEN 1 ELSE 0 END) FROM stations"
        ).fetchone()
        assert total >= 1000
        assert with_epa >= 900
        kol = conn.execute("SELECT eva_code, ic_id FROM stations WHERE name = 'Koluszki'").fetchone()
        assert kol["eva_code"] == "5100024"
        assert kol["ic_id"]
    finally:
        conn.close()


def test_scraper_logs_live_in_user_data_dir_and_dead_stations_db_deleted():
    user_logs = get_user_logs_dir()
    assert str(DEBUG_SNAPSHOTS_DIR).startswith(str(user_logs))
    assert str(LAST_SCAN_FILE).startswith(str(user_logs))
    dead_db = Path(__file__).resolve().parents[2] / "backend" / "stations.db"
    assert not dead_db.exists()


# ---------------------------------------------------------------------------
# 2. S1 + K6: CDP opt-in, missing Chrome Polish error, Direct GRM, composition, dual metro
# ---------------------------------------------------------------------------

@pytest.mark.asyncio
async def test_cdp_probe_skipped_unless_explicitly_opted_in(monkeypatch):
    monkeypatch.delenv("CHROME_CDP_URL", raising=False)
    monkeypatch.delenv("CHROME_CDP_ENABLED", raising=False)

    mock_pw = MagicMock()
    mock_pw.chromium.connect_over_cdp = AsyncMock()
    mock_browser = MagicMock()
    mock_pw.chromium.launch = AsyncMock(return_value=mock_browser)

    browser, is_cdp = await get_browser_instance(mock_pw, headless=True)
    assert browser is mock_browser
    assert is_cdp is False
    mock_pw.chromium.connect_over_cdp.assert_not_called()

    # With explicit CHROME_CDP_URL opt-in: connect_over_cdp MUST be called
    monkeypatch.setenv("CHROME_CDP_URL", "http://127.0.0.1:9223")
    cdp_browser = MagicMock()
    mock_pw.chromium.connect_over_cdp = AsyncMock(return_value=cdp_browser)
    browser2, is_cdp2 = await get_browser_instance(mock_pw, headless=True)
    assert browser2 is cdp_browser
    assert is_cdp2 is True
    mock_pw.chromium.connect_over_cdp.assert_awaited_once_with("http://127.0.0.1:9223", timeout=2000)


@pytest.mark.asyncio
async def test_missing_chrome_raises_clear_polish_error(monkeypatch):
    monkeypatch.delenv("CHROME_CDP_URL", raising=False)
    monkeypatch.delenv("CHROME_CDP_ENABLED", raising=False)

    mock_pw = MagicMock()
    mock_pw.chromium.launch = AsyncMock(side_effect=RuntimeError("Executable doesn't exist"))

    with pytest.raises(GraphicReservationUnavailableError) as exc_info:
        await get_browser_instance(mock_pw, headless=True)
    msg = str(exc_info.value)
    assert "Nie znaleziono przeglądarki" in msg
    assert "Google Chrome" in msg


def test_extract_sklad_composition_full_order_unavailable_and_wars_312():
    # Live ED250 Pendolino payload pattern verified on 2026-12-27:
    # wagony is int[] in physical order; wagon 3 has code "312" (WARS/Bistro) AND is in klasa2
    sklad = {
        "wagony": [1, 2, 3, 4, 5, 6, 7],
        "klasa1": [1],
        "klasa2": [2, 3, 4, 5, 6, 7],
        "wagonyNiedostepne": [6],
        "wagonyUdogodnienia": {
            "1": ["301"],
            "2": ["302", "310"],
            "3": ["302", "306", "307", "312"],
            "4": ["302"],
        },
        "wagonySchemat": {
            "1": "1001,OPEN",
            "2": "1002,OPEN",
            "3": "1003,OPEN",
            "4": "1004,OPEN",
            "5": "1005,OPEN",
            "6": "1006,OPEN",
            "7": "1007,OPEN",
        },
    }
    order, unavail, wars_no = extract_sklad_composition(sklad)
    assert order == [1, 2, 3, 4, 5, 6, 7]
    assert unavail == [6]
    assert wars_no == 3

    # Wagon 3 (hybrid bistro+class2) MUST still be scanned in class 2, while wagon 6 (unavailable) is skipped
    targets, has_key = select_grm_target_wagons(sklad, ticket_class=2)
    assert has_key is True
    target_nos = [w for w, _ in targets]
    assert "3" in target_nos
    assert "6" not in target_nos


@pytest.mark.asyncio
async def test_live_train_scanner_uses_direct_grm_after_template_captured_and_falls_back():
    mock_stops = [
        StationStop(seq=0, eva_code="5100065", name="Warszawa Centralna", arrival_min=0, departure_min=0, departure_time="10:00", arrival_time="10:00"),
        StationStop(seq=1, eva_code="5100024", name="Koluszki", arrival_min=55, departure_min=57, arrival_time="10:55", departure_time="10:57"),
        StationStop(seq=2, eva_code="5100190", name="Piotrków Trybunalski", arrival_min=80, departure_min=82, arrival_time="11:20", departure_time="11:22"),
        StationStop(seq=3, eva_code="5100007", name="Częstochowa", arrival_min=130, departure_min=130, arrival_time="12:10", departure_time="12:10"),
    ]
    epa_lookup = {
        "5100065": "5100136",
        "5100024": "5100047",
        "5100190": "5100092",
        "5100007": "5100014",
    }

    scanner = LiveTrainScanner(headless=True)
    pw_calls = []
    direct_calls = []

    async def mock_pw_scan(**kwargs):
        pw_calls.append((kwargs["from_station"], kwargs["to_station"]))
        # Segment 0 captures GRM template during Playwright scan
        scanner.scraper._direct_grm_session = {
            "template": {"host": "https://api-gateway.intercity.pl", "category": "IC", "train_no": "1644"},
            "use_v2": True,
            "parlament": "false",
            "headers": {"api_key": "test-uuid"},
        }
        return {"5": ["81"]}

    async def mock_direct_grm(**kwargs):
        direct_calls.append((kwargs["from_station"], kwargs["to_station"]))
        if kwargs["from_station"] == "Koluszki":
            return {"5": ["83"]}, False
        # Simulate transient failure on segment 2 -> must seamlessly fall back to Playwright
        return None, False

    scanner.scraper.scan_segment = AsyncMock(side_effect=mock_pw_scan)
    scanner.scraper.scan_segment_via_direct_grm = AsyncMock(side_effect=mock_direct_grm)

    with patch("backend.app.scraper.ebilet_seat_scraper.resolve_real_route", return_value=mock_stops), \
         patch("backend.app.scraper.ebilet_seat_scraper.filter_and_merge_stops", return_value=mock_stops), \
         patch("backend.app.scraper.ebilet_seat_scraper.get_station_epa_map", return_value=epa_lookup), \
         patch("backend.app.scraper.ebilet_seat_scraper.async_playwright") as mock_pw:
        mock_browser = AsyncMock()
        mock_ctx = AsyncMock()
        mock_page = MagicMock()
        mock_page.goto = AsyncMock()
        mock_page.close = AsyncMock()
        mock_page.add_init_script = AsyncMock()
        mock_page.route = AsyncMock()
        mock_page.set_default_timeout = MagicMock()
        mock_browser.new_context.return_value = mock_ctx
        mock_ctx.new_page.return_value = mock_page
        mock_ctx.storage_state = AsyncMock(return_value={})
        mock_pw_inst = AsyncMock()
        mock_pw_inst.chromium.launch.return_value = mock_browser
        mock_pw.return_value.__aenter__.return_value = mock_pw_inst

        full_map = await scanner.scan_full_train(
            from_station="Warszawa Centralna",
            to_station="Częstochowa",
            travel_date="2026-12-27",
            train_number="IC 1644",
            fast_path=False,
        )

    assert len(full_map.segments) == 3
    assert ("Warszawa Centralna", "Koluszki") in pw_calls
    assert ("Koluszki", "Piotrków Trybunalski") in direct_calls
    assert ("Koluszki", "Piotrków Trybunalski") not in pw_calls
    # Segment 2 attempted Direct GRM, got None, fell back seamlessly to Playwright
    assert ("Piotrków Trybunalski", "Częstochowa") in direct_calls
    assert ("Piotrków Trybunalski", "Częstochowa") in pw_calls
    assert full_map.segments[1].carriages == {"5": ["83"]}
    assert full_map.segments[1].arrival_time == "11:20"


@pytest.mark.asyncio
async def test_four_stop_dual_metro_boundary_merge_uses_final_stop():
    """Verifies 4-stop route with BOTH tail and head unsellable metro hops uses stops[-1] (not stops[2])."""
    mock_stops = [
        StationStop(seq=0, eva_code="5100065", name="Warszawa Centralna", arrival_min=0, departure_min=0, departure_time="10:00", arrival_time="10:00"),
        StationStop(seq=1, eva_code="5100067", name="Warszawa Zachodnia", arrival_min=5, departure_min=6, arrival_time="10:05", departure_time="10:06"),
        StationStop(seq=2, eva_code="5100009", name="Gdańsk Główny", arrival_min=180, departure_min=182, arrival_time="13:00", departure_time="13:02"),
        StationStop(seq=3, eva_code="5101307", name="Gdańsk Wrzeszcz", arrival_min=188, departure_min=188, arrival_time="13:08", departure_time="13:08"),
    ]
    scanner = LiveTrainScanner(headless=True)

    async def mock_scan(**kwargs):
        f_st, t_st = kwargs["from_station"], kwargs["to_station"]
        if (f_st, t_st) == ("Warszawa Centralna", "Warszawa Zachodnia"):
            raise GraphicReservationUnavailableError("SCRAPE_ERROR: Nie znaleziono pociągu")
        if (f_st, t_st) == ("Gdańsk Główny", "Gdańsk Wrzeszcz"):
            raise GraphicReservationUnavailableError("SCRAPE_ERROR: Nie znaleziono pociągu")
        return {"8": ["44"]}

    scanner.scraper.scan_segment = AsyncMock(side_effect=mock_scan)

    with patch("backend.app.scraper.ebilet_seat_scraper.resolve_real_route", return_value=mock_stops), \
         patch("backend.app.scraper.ebilet_seat_scraper.filter_and_merge_stops", return_value=mock_stops), \
         patch("backend.app.scraper.ebilet_seat_scraper.get_station_epa_map", return_value={}), \
         patch("backend.app.scraper.ebilet_seat_scraper.async_playwright") as mock_pw:
        mock_browser = AsyncMock()
        mock_ctx = AsyncMock()
        mock_page = MagicMock()
        mock_page.goto = AsyncMock()
        mock_page.close = AsyncMock()
        mock_page.add_init_script = AsyncMock()
        mock_page.route = AsyncMock()
        mock_page.set_default_timeout = MagicMock()
        mock_browser.new_context.return_value = mock_ctx
        mock_ctx.new_page.return_value = mock_page
        mock_ctx.storage_state = AsyncMock(return_value={})
        mock_pw_inst = AsyncMock()
        mock_pw_inst.chromium.launch.return_value = mock_browser
        mock_pw.return_value.__aenter__.return_value = mock_pw_inst

        full_map = await scanner.scan_full_train(
            from_station="Warszawa Centralna",
            to_station="Gdańsk Wrzeszcz",
            travel_date="2026-12-27",
            train_number="IC 1516",
            fast_path=False,
        )

    assert len(full_map.segments) == 1
    seg = full_map.segments[0]
    assert seg.from_station == "Warszawa Centralna"
    assert seg.to_station == "Gdańsk Wrzeszcz"
    # Must reflect full duration 188 min (stops[-1]), NOT 180 min (stops[2])!
    assert seg.duration_min == 188
    assert seg.arrival_time == "13:08"


def test_dynamic_app_version_and_multi_passenger_booking_url():
    original = get_eic_app_version()
    try:
        assert original == "1.6.31"
        update_eic_app_version("1.7.2_desktop")
        assert get_eic_app_version() == "1.7.2"
        update_eic_app_version("not-a-version")
        assert get_eic_app_version() == "1.7.2"
    finally:
        update_eic_app_version(original)

    u1 = build_eic_search_url("5100065", "5100028", "2026-12-27", "12:00", passenger_count=1)
    assert "ticket100=1010&" in u1
    u3 = build_eic_search_url("5100065", "5100028", "2026-12-27", "12:00", passenger_count=3)
    assert "ticket100=1010;1010;1010&" in u3
    # Clamped at e-IC hard cap of 6 passengers
    u8 = build_eic_search_url("5100065", "5100028", "2026-12-27", "12:00", passenger_count=8)
    assert "ticket100=1010;1010;1010;1010;1010;1010&" in u8


def test_parse_hafas_delay_minutes_live_patterns():
    delayed_html = (
        '<td><span>odj.</span> <span>14:00</span> '
        '<span class="prognosis">&#32;<span class="rtinfo">ok.&nbsp;+30&nbsp;min.</span></span></td>'
        '<td><span>przyj.</span> <span>17:15</span></td>'
    )
    assert parse_hafas_delay_minutes(delayed_html) == 30

    ontime_html = '<td><span>odj.</span> <span>14:00</span> <img src="/hafas-res/img/rt_on_time.gif" /></td>'
    assert parse_hafas_delay_minutes(ontime_html) == 0

    unknown_html = '<td><span>odj.</span> <span>14:00</span> &nbsp;</td>'
    assert parse_hafas_delay_minutes(unknown_html) is None


# ---------------------------------------------------------------------------
# 3. K4 + K5 + S2 + S3: Non-GRM, LRU analysis_id, exclusions, UIC 580, day_offset, seat_matrix
# ---------------------------------------------------------------------------

def test_non_grm_morning_hours_padding_and_price_per_person():
    stop_am = StationStop(
        seq=0, eva_code="5100065", name="Warszawa Centralna", arrival_min=0, departure_min=0, departure_time="7:05"
    )
    assert _format_dep_datetime(stop_am, "2026-12-27", {}) == "2026-12-27 07:05:00"

    stop_am2 = StationStop(
        seq=1, eva_code="5100024", name="Koluszki", arrival_min=55, departure_min=56, departure_time="9:30"
    )
    assert _format_dep_datetime(stop_am2, "2026-12-27", {}) == "2026-12-27 09:30:00"

    # Total 9100 grosze for 2 pax -> 45.50 PLN per person
    ceny = [{"klasa": 2, "cena": 9100, "komunikaty": [], "komunikatTekst": ""}]
    parsed = parse_sprawdz_ceny_entry(ceny, ticket_class=2, passenger_count=2)
    assert parsed["has_standard_seats"] is True
    assert parsed["price_pln"] == 45.50


@pytest.mark.asyncio
async def test_non_grm_scrape_error_not_false_overbooked_and_clamps_pax_to_6():
    stops = [
        StationStop(seq=0, eva_code="5100069", name="Wrocław Główny", arrival_min=0, departure_min=0, departure_time="7:05", arrival_time="7:05"),
        StationStop(seq=1, eva_code="5100046", name="Opole Główne", arrival_min=48, departure_min=50, departure_time="7:55", arrival_time="7:53"),
        StationStop(seq=2, eva_code="5100065", name="Warszawa Centralna", arrival_min=240, departure_min=240, departure_time="11:05", arrival_time="11:05"),
    ]

    # Case A: empty short_codes (network failure) -> SCRAPE_ERROR, NOT OVERBOOKED
    async def failing_check(pairs):
        return {}

    plan_empty = await plan_non_grm_legs(stops, {}, {}, "IC 6138", "IC", "2026-12-27", 2, failing_check)
    assert all(leg.get("scrape_error") is True for leg in plan_empty["legs"])
    assert all(leg.get("standing_status") is None for leg in plan_empty["legs"])

    # Case B: end-to-end scan_non_grm_train with empty short_codes reports status == "SCRAPE_ERROR"
    with patch("backend.app.scraper.non_grm_scanner.resolve_real_route", return_value=stops), \
         patch("backend.app.scraper.non_grm_scanner.filter_and_merge_stops", return_value=stops), \
         patch("backend.app.scraper.non_grm_scanner.resolve_eic_short_codes", new=AsyncMock(return_value=({}, "IC", {}))):
        resp = await scan_non_grm_train(
            from_station="Wrocław Główny",
            to_station="Warszawa Centralna",
            travel_date="2026-12-27",
            train_number="IC 6138",
            dep_time="7:05",
            ticket_class=2,
            passenger_count=8,
        )
    assert resp.no_seatmap_mode is True
    assert resp.train_number == "IC 6138"
    assert resp.passenger_count == 8
    assert all(seg["status"] == "SCRAPE_ERROR" for seg in resp.segments)
    assert all(seg["standing_status"] is None for seg in resp.segments)

    # Case C: batch_check_sprawdz_ceny_lite clamps podrozni to 6 when passenger_count == 8
    captured_payloads = []
    mock_client = MagicMock()
    mock_resp = MagicMock()
    mock_resp.raise_for_status = MagicMock()
    mock_resp.json.return_value = {"cenyPolaczen": [{"idPolaczenia": 0, "ceny": [{"klasa": 2, "cena": 27300, "komunikaty": [], "komunikatTekst": ""}]}]}

    async def fake_post(url, json=None, headers=None, timeout=None):
        captured_payloads.append(json)
        return mock_resp

    mock_client.post = AsyncMock(side_effect=fake_post)
    res_batch = await batch_check_sprawdz_ceny_lite(
        mock_client, [(0, "2026-12-27 07:05:00", 100, 200)], 6138, "IC", 2, passenger_count=8
    )
    assert len(captured_payloads[0]["podrozni"]) == 6
    assert res_batch[0]["price_pln"] == 45.50


def test_check_grm_available_browser_fallback_on_403(monkeypatch):
    class Resp403:
        status_code = 403

    monkeypatch.setattr(non_grm_scanner.httpx, "get", lambda *a, **kw: Resp403())
    called = []
    monkeypatch.setattr(
        non_grm_scanner,
        "_check_grm_available_via_browser",
        lambda url: (called.append(url) or False),
    )
    assert check_grm_available("IC 6138", "2026-12-27") is False
    assert len(called) == 1


def test_uic_580_compartment_fallback_numbering():
    comp = ["81", "82", "83", "84", "85", "86"]
    assert _pkp_compartment_neighbors("85", comp) == ["83"]
    assert _pkp_compartment_neighbors("86", comp) == ["84"]
    assert _pkp_compartment_neighbors("81", comp) == ["83"]
    assert _pkp_compartment_neighbors("82", comp) == ["84"]
    assert set(_pkp_compartment_neighbors("83", comp)) == {"81", "85"}
    assert set(_pkp_compartment_neighbors("84", comp)) == {"82", "86"}

    layout = synthesize_fallback_wagon_layout(carriage_no=4, seat_numbers=["81", "83", "85"])
    by_no = {s["seat_no"]: s for s in layout["seats"]}
    assert TAG_WINDOW in by_no["85"]["tags"] and TAG_WINDOW in by_no["86"]["tags"]
    assert TAG_AISLE in by_no["81"]["tags"] and TAG_AISLE in by_no["82"]["tags"]
    assert TAG_WINDOW not in by_no["83"]["tags"] and TAG_AISLE not in by_no["83"]["tags"]


def test_excluded_carriages_and_excluded_seats_in_solo_and_group_modes():
    stations = ["A", "B", "C"]
    durations = [40, 40]
    avail = {
        "5_81": [1, 1],
        "5_83": [1, 1],
        "7_21": [1, 1],
        "7_23": [1, 1],
    }
    meta = {
        uid: SeatMeta(
            seat_uid=uid,
            carriage_no=int(uid.split("_")[0]),
            seat_no=uid.split("_")[1],
            compartment_no=int(uid.split("_")[1]) // 10,
        )
        for uid in avail
    }

    # Solo: exclude entire carriage 5 -> must only use carriage 7 (even in fallback)
    solo_ex_car = solve_top_strategies(
        avail, meta, stations, durations, config=OptimizerConfig(excluded_carriages=[5]), top_k=3
    )
    assert solo_ex_car
    assert all(st.carriage_no == 7 for strat in solo_ex_car for st in strat.steps)

    # Solo: exclude seat 5_81 and carriage 7 -> must pick 5_83 and NOT list 5_81 in alternatives
    solo_ex_seat = solve_top_strategies(
        avail, meta, stations, durations, config=OptimizerConfig(excluded_carriages=[7], excluded_seats=["5_81"]), top_k=2
    )
    assert len(solo_ex_seat) == 1
    assert solo_ex_seat[0].steps[0].seat_uid == "5_83"
    assert "81" not in solo_ex_seat[0].steps[0].alternative_seats_in_same_carriage

    # Solo: excluding all carriages returns empty list
    assert solve_top_strategies(
        avail, meta, stations, durations, config=OptimizerConfig(excluded_carriages=[5, 7])
    ) == []

    # Group TOGETHER: exclude carriage 5 -> pair must land in carriage 7
    grp_tog = solve_group_strategies(
        avail,
        meta,
        stations,
        durations,
        config=OptimizerConfig(excluded_carriages=[5]),
        passenger_count=2,
        group_mode="TOGETHER",
        top_k=2,
    )
    assert grp_tog
    assert grp_tog[0].carriages_used == [7]
    assert set(grp_tog[0].steps[0].group_seat_uids) == {"7_21", "7_23"}

    # Group SPLIT_ALLOWED: exclude carriage 5 -> both passengers must land in carriage 7
    grp_split = solve_group_strategies(
        avail,
        meta,
        stations,
        durations,
        config=OptimizerConfig(excluded_carriages=[5]),
        passenger_count=2,
        group_mode="SPLIT_ALLOWED",
        top_k=2,
    )
    assert grp_split
    assert grp_split[0].carriages_used == [7]
    assert {s.seat_uid for s in grp_split[0].steps} == {"7_21", "7_23"}

    # Group SPLIT_ALLOWED: exclude 5_81 -> neither passenger uses 5_81
    grp_split_seat = solve_group_strategies(
        avail,
        meta,
        stations,
        durations,
        config=OptimizerConfig(excluded_seats=["5_81"]),
        passenger_count=2,
        group_mode="SPLIT_ALLOWED",
        top_k=1,
    )
    assert grp_split_seat
    assert "5_81" not in {s.seat_uid for s in grp_split_seat[0].steps}


def test_lru_analysis_id_recompute_exclusions_and_non_grm_cache(monkeypatch):
    main_mod._cached_analyses.clear()

    # Create 12 distinct text analyses -> LRU size 10 keeps the last 10 and evicts first 2
    ids = []
    for idx in range(12):
        carriage = 3 + idx
        raw_text = f"StacjaA - StacjaB 10:00\nW{carriage} m81/m83\n"
        r = client.post("/api/v1/optimize-from-text", json={"raw_text": raw_text})
        assert r.status_code == 200
        body = r.json()
        assert body["analysis_id"]
        ids.append((body["analysis_id"], carriage))

    # Evicted first ID returns 404
    r_evicted = client.post("/api/v1/recompute", json={"analysis_id": ids[0][0], "profile": "BALANCED"})
    assert r_evicted.status_code == 404

    # Older surviving ID (index 2 -> carriage 5) recomputes carriage 5, NOT latest carriage 14!
    old_id, old_car = ids[2]
    r_old = client.post("/api/v1/recompute", json={"analysis_id": old_id, "profile": "BALANCED"})
    assert r_old.status_code == 200
    assert r_old.json()["analysis_id"] == old_id
    assert r_old.json()["strategies"][0]["steps"][0]["carriage_no"] == old_car

    # Offline exclusion via /api/v1/recompute
    r_ex = client.post(
        "/api/v1/recompute",
        json={"analysis_id": old_id, "excluded_seats": [f"{old_car}_81"]},
    )
    assert r_ex.status_code == 200
    assert r_ex.json()["strategies"][0]["steps"][0]["seat_no"] == "83"
    assert r_ex.json()["excluded_seats"] == [f"{old_car}_81"]

    # Non-GRM scan populates LRU cache and returns analysis_id & train_number
    async def mock_non_grm(**kwargs):
        return AnalyzeResponse(
            train_number=kwargs["train_number"],
            stations=["Wrocław Główny", "Warszawa Centralna"],
            segments=[{"segment_index": 0, "from_station": "Wrocław Główny", "to_station": "Warszawa Centralna", "status": "OK"}],
            strategies=[
                StrategyResponse(
                    rank=1,
                    title="100% Trasy z miejscem siedzącym (przydział e-IC)",
                    total_score=1000.0,
                    transfers_count=0,
                    total_standing_min=0,
                    carriages_used=[],
                    steps=[
                        StepResponse(
                            seat_uid="AUTO_0_1",
                            carriage_no=0,
                            seat_no="AUTO",
                            from_station_idx=0,
                            to_station_idx=1,
                            from_station_name="Wrocław Główny",
                            to_station_name="Warszawa Centralna",
                            duration_min=240,
                            departure_time="07:05",
                            arrival_time="11:05",
                            price_pln=45.50,
                        )
                    ],
                )
            ],
            seat_matrix=[],
            no_seatmap_mode=True,
            passenger_count=kwargs.get("passenger_count", 1),
            group_mode=kwargs.get("group_mode", "TOGETHER"),
        )

    monkeypatch.setattr(main_mod, "check_grm_available", lambda *a, **kw: False)
    monkeypatch.setattr(main_mod, "scan_non_grm_train", mock_non_grm)

    r_ng = client.post(
        "/api/v1/optimize",
        json={
            "from_station": "Wrocław Główny",
            "to_station": "Warszawa Centralna",
            "date": "2026-12-27",
            "time": "07:05",
            "train_number": "IC 6138",
            "passenger_count": 2,
            "group_mode": "SPLIT_ALLOWED",
        },
    )
    assert r_ng.status_code == 200
    ng_body = r_ng.json()
    assert ng_body["analysis_id"]
    assert ng_body["train_number"] == "IC 6138"
    assert ng_body["passenger_count"] == 2
    assert ng_body["group_mode"] == "SPLIT_ALLOWED"

    # Recompute with Non-GRM analysis_id returns Non-GRM response (never previous GRM train!)
    r_ng_rec = client.post("/api/v1/recompute", json={"analysis_id": ng_body["analysis_id"]})
    assert r_ng_rec.status_code == 200
    assert r_ng_rec.json()["no_seatmap_mode"] is True
    assert r_ng_rec.json()["train_number"] == "IC 6138"


def test_train_route_day_offset_and_optimize_metadata_and_step_times(monkeypatch):
    overnight_stops = [
        StationStop(seq=0, eva_code="5100065", name="Warszawa Centralna", arrival_min=0, departure_min=0, departure_time="23:30", arrival_time="23:30", day_offset=0),
        StationStop(seq=1, eva_code="5100024", name="Koluszki", arrival_min=55, departure_min=57, arrival_time="00:25", departure_time="00:27", day_offset=1),
        StationStop(seq=2, eva_code="5100028", name="Kraków Główny", arrival_min=175, departure_min=175, arrival_time="02:25", departure_time="02:25", day_offset=1),
    ]
    monkeypatch.setattr(main_mod, "resolve_real_route", lambda **kw: overnight_stops)
    monkeypatch.setattr(main_mod, "filter_and_merge_stops", lambda stops, **kw: stops)

    r_route = client.get(
        "/api/v1/train-route",
        params={"from_station": "Warszawa Centralna", "to_station": "Kraków Główny", "date": "2026-12-26", "train_number": "TLK 53171"},
    )
    assert r_route.status_code == 200
    assert [s["day_offset"] for s in r_route.json()["stops"]] == [0, 1, 1]

    captured_scan_date = {}

    async def mock_scan(self, **kwargs):
        captured_scan_date["travel_date"] = kwargs["travel_date"]
        return FullTrainAvailabilityMap(
            train_number="EIP 5300",
            travel_date=kwargs["travel_date"],
            fast_path_used=False,
            total_route_segments=2,
            carriage_order=[1, 2, 3, 4, 5, 6, 7],
            unavailable_carriages=[6],
            wars_carriage_no=3,
            segments=[
                SegmentAvailabilityMap(
                    segment_index=0,
                    from_station="Koluszki",
                    to_station="Piotrków Trybunalski",
                    departure_time="00:27",
                    arrival_time="00:52",
                    duration_min=25,
                    carriages={"5": ["81"], "7": ["31"]},
                    seat_tags={"7_31": [TAG_BIKE]},
                    status="OK",
                ),
                SegmentAvailabilityMap(
                    segment_index=1,
                    from_station="Piotrków Trybunalski",
                    to_station="Kraków Główny",
                    departure_time="00:54",
                    arrival_time="02:25",
                    duration_min=91,
                    carriages={"5": ["81"], "7": ["31"]},
                    seat_tags={"7_31": [TAG_BIKE]},
                    status="OK",
                ),
            ],
        )

    monkeypatch.setattr(LiveTrainScanner, "scan_full_train", mock_scan)

    r_opt = client.post(
        "/api/v1/optimize",
        json={
            "from_station": "Koluszki",
            "to_station": "Kraków Główny",
            "date": "2026-12-26",
            "day_offset": 1,
            "time": "00:27",
            "train_number": "EIP 5300",
        },
    )
    assert r_opt.status_code == 200
    assert captured_scan_date["travel_date"] == "2026-12-27"
    body = r_opt.json()
    assert body["train_number"] == "EIP 5300"
    assert body["analysis_id"]
    assert body["unavailable_carriages"] == [6]
    assert body["wars_carriage_no"] == 3
    assert body["carriage_order"] == [1, 2, 3, 4, 5, 6, 7]
    assert len(body["distinct_profiles"]) >= 1
    # Step carries exact departure_time and arrival_time
    step0 = body["strategies"][0]["steps"][0]
    assert step0["departure_time"] == "00:27"
    assert step0["arrival_time"] == "02:25"
    # seat_matrix keeps BIKE seat 7_31 even though allow_bike defaults to False
    matrix_uids = {s["seat_uid"]: s["seat_tags"] for s in body["seat_matrix"]}
    assert "7_31" in matrix_uids and TAG_BIKE in matrix_uids["7_31"]
    assert step0["seat_uid"] == "5_81"


def test_bike_suggestion_respects_group_mode(monkeypatch):
    # 2 passengers TOGETHER: only 1 normal seat on seg 0, plus 1 bike seat on seg 0 (and 2 normal seats on seg 1).
    # Without bike: pair must stand on seg 0 (30 min). With bike: pair sits 100% of route -> triggers suggestion!
    sample_map = FullTrainAvailabilityMap(
        train_number="IC 6120",
        travel_date="2026-12-27",
        fast_path_used=False,
        total_route_segments=2,
        segments=[
            SegmentAvailabilityMap(
                segment_index=0,
                from_station="A",
                to_station="B",
                departure_time="10:00",
                arrival_time="10:30",
                duration_min=30,
                carriages={"7": ["11", "13"]},
                seat_tags={"7_13": [TAG_BIKE]},
                status="OK",
            ),
            SegmentAvailabilityMap(
                segment_index=1,
                from_station="B",
                to_station="C",
                departure_time="10:32",
                arrival_time="11:32",
                duration_min=60,
                carriages={"7": ["11", "13", "15"]},
                seat_tags={"7_13": [TAG_BIKE]},
                status="OK",
            ),
        ],
    )

    async def mock_scan(self, **kwargs):
        return sample_map

    monkeypatch.setattr(LiveTrainScanner, "scan_full_train", mock_scan)

    # For 1 passenger: seat 7_11 covers 100% -> NO bike suggestion needed
    r_solo = client.post(
        "/api/v1/optimize",
        json={"from_station": "A", "to_station": "C", "date": "2026-12-27", "train_number": "IC 6120", "passenger_count": 1},
    )
    assert r_solo.status_code == 200
    assert r_solo.json()["bike_suggestion"] is None

    # For 2 passengers TOGETHER: enabling bike eliminates 30 min standing -> bike_suggestion MUST trigger!
    r_group = client.post(
        "/api/v1/recompute",
        json={"analysis_id": r_solo.json()["analysis_id"], "passenger_count": 2, "group_mode": "TOGETHER"},
    )
    assert r_group.status_code == 200
    assert r_group.json()["strategies"][0]["total_standing_min"] == 30
    assert r_group.json()["bike_suggestion"] is not None
    assert "100%" in r_group.json()["bike_suggestion"]


@pytest.mark.asyncio
async def test_non_grm_scan_can_be_cancelled_via_tracker_task(monkeypatch):
    import httpx as _httpx

    started = asyncio.Event()

    async def slow_non_grm(**kwargs):
        started.set()
        await asyncio.sleep(10.0)
        raise AssertionError("Should have been cancelled")

    monkeypatch.setattr(main_mod, "check_grm_available", lambda *a, **kw: False)
    monkeypatch.setattr(main_mod, "scan_non_grm_train", slow_non_grm)

    transport = _httpx.ASGITransport(app=app)
    async with _httpx.AsyncClient(transport=transport, base_url="http://test") as ac:
        req_task = asyncio.create_task(
            ac.post(
                "/api/v1/optimize",
                json={
                    "from_station": "Wrocław Główny",
                    "to_station": "Warszawa Centralna",
                    "date": "2026-12-27",
                    "time": "07:05",
                    "train_number": "IC 6138",
                    "scan_id": "cancel-non-grm-test",
                },
            )
        )
        await asyncio.wait_for(started.wait(), timeout=2.0)
        cancel_res = await ac.post("/api/v1/scan-cancel", json={"scan_id": "cancel-non-grm-test"})
        assert cancel_res.status_code == 200
        assert cancel_res.json()["status"] == "cancelled"
        resp = await asyncio.wait_for(req_task, timeout=2.0)
        assert resp.status_code == 499


def test_desktop_startup_error_dialog_helper(monkeypatch):
    import desktop.siadaicie_desktop as desk

    calls = []
    monkeypatch.setattr(desk.sys, "platform", "win32")
    fake_user32 = MagicMock()
    fake_user32.MessageBoxW = MagicMock(side_effect=lambda *a: calls.append(a))
    monkeypatch.setattr(desk.ctypes, "windll", MagicMock(user32=fake_user32), raising=False)

    desk._show_startup_error_dialog("SiadaICie", "Test error")
    assert len(calls) == 1
    assert calls[0][1] == "Test error"
    assert calls[0][2] == "SiadaICie"


def test_factored_dag_dp_exact_equivalence_and_high_availability_performance():
    import random
    import time
    from backend.app.engine.scorer import get_profile_multipliers
    from backend.app.optimizer.solver import (
        _build_layout_seat_index,
        _build_privacy_context,
        calculate_transfer_penalty,
        find_optimal_path,
        generate_candidate_blocks,
        score_single_block,
    )

    def _brute_force_dp(blocks, durations, cfg, req_seat=False, pctx=None, layouts=None, co=None):
        n = len(durations)
        tot = sum(durations)
        _, tm = get_profile_multipliers(cfg.profile)
        l_idx = _build_layout_seat_index(layouts) if layouts else None
        if cfg.profile == OptimizationProfile.MINIMAL_TRANSFERS and not req_seat:
            seated = [b for b in blocks if not b.is_standing]
            if seated:
                r = _brute_force_dp(seated, durations, cfg, True, pctx, layouts, co)
                if r is not None:
                    return r
        by_s = {i: [] for i in range(n)}
        for b in blocks:
            by_s[b.start_seg].append(b)
        dp, dps = {}, {}
        for s in range(n - 1, -1, -1):
            for b in by_s[s]:
                sc = score_single_block(b, tot, n, cfg, durations, pctx)
                if b.end_seg == n:
                    dp[b.block_id] = sc
                    if not b.is_standing:
                        dps[b.block_id] = sc
                    continue
                bv, bsv = float("-inf"), float("-inf")
                for nb in by_s[b.end_seg]:
                    if not b.is_standing and b.seat.seat_uid == nb.seat.seat_uid:
                        continue
                    pen = calculate_transfer_penalty(b.seat, nb.seat, nb.is_standing, cfg, layouts, co, l_idx)
                    if req_seat and (b.is_standing != nb.is_standing):
                        pen = cfg.p_base_transfer * tm * 0.35 + 100.0
                    if nb.block_id in dp:
                        v = sc - pen + dp[nb.block_id]
                        if v > bv:
                            bv = v
                    if req_seat:
                        tbl = dp if not b.is_standing else dps
                        if nb.block_id in tbl:
                            sv = sc - pen + tbl[nb.block_id]
                            if sv > bsv:
                                bsv = sv
                if bv > float("-inf"):
                    dp[b.block_id] = bv
                if req_seat and bsv > float("-inf"):
                    dps[b.block_id] = bsv
        tbl = dps if req_seat else dp
        best = float("-inf")
        for b in by_s[0]:
            if b.block_id in tbl and tbl[b.block_id] > best:
                best = tbl[b.block_id]
        return best if best > float("-inf") else None

    rng = random.Random(2026)
    for trial in range(12):
        n = rng.randint(3, 6)
        durs = [rng.randint(10, 40) for _ in range(n)]
        sts = [f"S{i}" for i in range(n + 1)]
        avail, meta, layouts = {}, {}, {}
        use_layout = trial % 2 == 0
        for c in (11, 12, 13, 14):
            sl = []
            for comp in range(1, 4):
                for slot in range(1, 5):
                    sno = str(comp * 10 + slot)
                    uid = f"{c}_{sno}"
                    vec = [1 if rng.random() < 0.45 else 0 for _ in range(n)]
                    if any(vec):
                        avail[uid] = vec
                        meta[uid] = SeatMeta(seat_uid=uid, carriage_no=c, seat_no=sno, compartment_no=comp)
                    if use_layout and not (trial % 4 == 0 and slot == 4):
                        sl.append({
                            "seat_no": sno,
                            "x": comp * 40.0 + (slot % 2) * 15.0,
                            "y": (slot // 2) * 20.0,
                            "compartment": comp,
                            "neighbors": [str(comp * 10 + (slot + 1 if slot % 2 == 1 else slot - 1))],
                        })
            if use_layout:
                layouts[str(c)] = {"carriage_no": c, "layout_type": "compartment", "seats": sl}
        blocks = generate_candidate_blocks(avail, meta, durs)
        pctx = _build_privacy_context(avail, meta, layouts if use_layout else None, n)
        co = [14, 12, 11, 13] if trial % 2 == 0 else None
        for prof in OptimizationProfile:
            for req in (False, True):
                cfg = OptimizerConfig(
                    profile=prof,
                    wars_carriage_no=12 if trial % 3 == 0 else None,
                    disconnected_carriages=[(12, 13)] if trial % 4 == 0 else [],
                )
                ref = _brute_force_dp(blocks, durs, cfg, req, pctx, layouts if use_layout else None, co)
                got = find_optimal_path(
                    blocks, sts, durs, cfg,
                    require_at_least_one_seat=req,
                    privacy_ctx=pctx,
                    wagon_layouts=layouts if use_layout else None,
                    carriage_order=co,
                )
                assert (ref is None) == (got is None)
                if ref is not None and got is not None:
                    assert abs(ref - got[0]) < 1e-6

    # High-availability 14-segment / 360-seat regression guard (previously >60s per profile)
    num_segs = 14
    stations = [f"Stacja_{i}" for i in range(num_segs + 1)]
    durations = [18, 22, 15, 25, 20, 17, 24, 19, 16, 21, 14, 18, 12, 15]
    avail, meta, layouts = {}, {}, {}
    for c in range(11, 17):
        seats_l = []
        for comp in range(1, 11):
            for slot in range(1, 7):
                sno = str(comp * 10 + slot)
                uid = f"{c}_{sno}"
                if slot in (1, 2):
                    vec = [1] * num_segs
                elif slot == 3:
                    vec = [1 if s != (comp % num_segs) else 0 for s in range(num_segs)]
                elif slot == 4:
                    vec = [1 if s < 8 else 0 for s in range(num_segs)]
                elif slot == 5:
                    vec = [1 if s >= 5 else 0 for s in range(num_segs)]
                else:
                    vec = [1 if (s + comp) % 3 != 0 else 0 for s in range(num_segs)]
                avail[uid] = vec
                meta[uid] = SeatMeta(seat_uid=uid, carriage_no=c, seat_no=sno, compartment_no=comp)
                seats_l.append({
                    "seat_no": sno,
                    "x": comp * 40.0 + (slot % 2) * 15.0,
                    "y": (slot // 2) * 20.0,
                    "compartment": comp,
                    "neighbors": [str(comp * 10 + (slot + 1 if slot % 2 == 1 else slot - 1))],
                })
        layouts[str(c)] = {"carriage_no": c, "layout_type": "compartment", "seats": seats_l}

    t0 = time.perf_counter()
    for prof in OptimizationProfile:
        res = solve_top_strategies(
            avail, meta, stations, durations,
            config=OptimizerConfig(profile=prof),
            top_k=3, wagon_layouts=layouts, carriage_order=[11, 12, 13, 14, 15, 16],
        )
        assert len(res) == 3
    res_split = solve_group_strategies(
        avail, meta, stations, durations,
        config=OptimizerConfig(), top_k=3, wagon_layouts=layouts,
        carriage_order=[11, 12, 13, 14, 15, 16], passenger_count=2, group_mode="SPLIT_ALLOWED",
    )
    assert len(res_split) == 3
    res_together = solve_group_strategies(
        avail, meta, stations, durations,
        config=OptimizerConfig(), top_k=3, wagon_layouts=layouts,
        carriage_order=[11, 12, 13, 14, 15, 16], passenger_count=2, group_mode="TOGETHER",
    )
    assert len(res_together) == 3
    elapsed = time.perf_counter() - t0
    assert elapsed < 10.0, f"Expected all 6 high-availability 14-seg solves under 10s, took {elapsed:.2f}s"


def test_multi_carriage_together_group_transfer_instruction():
    stations = ["Wrocław Główny", "Lubliniec", "Warszawa Centralna"]
    durations = [90, 150]
    avail = {
        "11_55": [1, 1],
        "12_64": [1, 0],
        "11_93": [0, 1],
    }
    meta = {
        "11_55": SeatMeta(seat_uid="11_55", carriage_no=11, seat_no="55", compartment_no=5),
        "12_64": SeatMeta(seat_uid="12_64", carriage_no=12, seat_no="64", compartment_no=6),
        "11_93": SeatMeta(seat_uid="11_93", carriage_no=11, seat_no="93", compartment_no=9),
    }
    res = solve_group_strategies(avail, meta, stations, durations, passenger_count=2, group_mode="TOGETHER")
    assert res
    strat = res[0]
    assert len(strat.steps) == 2
    assert strat.steps[0].seat_no == "W11 m.55, W12 m.64"
    instr1 = strat.steps[1].transfer_instruction or ""
    assert instr1
    assert "w wagonie 11" not in instr1


def test_factored_dag_dp_exact_match_on_adversarial_edge_cases():
    """
    Regression test for Tier-1 fallback exactness: single-digit seats (1..9), open-saloon seats
    ending in 9/0 (19, 18, 17), >16-seat fallback compartments, p_base_transfer=0, zero durations,
    and partial asymmetric wagon layouts must ALL match naive brute-force DP within 1e-6.
    """
    import random
    from backend.app.engine.scorer import get_profile_multipliers
    from backend.app.optimizer.solver import (
        _build_layout_seat_index,
        calculate_transfer_penalty,
        find_optimal_path,
        generate_candidate_blocks,
        score_single_block,
    )

    def _bf(blocks, durs, cfg, req=False, wl=None, co=None):
        n = len(durs)
        tot = sum(durs)
        _, tm = get_profile_multipliers(cfg.profile)
        l_idx = _build_layout_seat_index(wl) if wl else None
        if cfg.profile == OptimizationProfile.MINIMAL_TRANSFERS and not req:
            seated = [b for b in blocks if not b.is_standing]
            if seated:
                r = _bf(seated, durs, cfg, True, wl, co)
                if r is not None:
                    return r
        by_s = {i: [] for i in range(n)}
        for b in blocks:
            by_s[b.start_seg].append(b)
        dp, dps = {}, {}
        for s in range(n - 1, -1, -1):
            for b in by_s[s]:
                sc = score_single_block(b, tot, n, cfg, durs)
                if b.end_seg == n:
                    dp[b.block_id] = sc
                    if not b.is_standing:
                        dps[b.block_id] = sc
                    continue
                bv, bsv = float("-inf"), float("-inf")
                for nb in by_s[b.end_seg]:
                    if not b.is_standing and b.seat.seat_uid == nb.seat.seat_uid:
                        continue
                    pen = calculate_transfer_penalty(b.seat, nb.seat, nb.is_standing, cfg, wl, co, l_idx)
                    if req and (b.is_standing != nb.is_standing):
                        pen = cfg.p_base_transfer * tm * 0.35 + 100.0
                    if nb.block_id in dp:
                        bv = max(bv, sc - pen + dp[nb.block_id])
                    if req:
                        tbl = dp if not b.is_standing else dps
                        if nb.block_id in tbl:
                            bsv = max(bsv, sc - pen + tbl[nb.block_id])
                if bv > float("-inf"):
                    dp[b.block_id] = bv
                if req and bsv > float("-inf"):
                    dps[b.block_id] = bsv
        tbl = dps if req else dp
        best = max((tbl[b.block_id] for b in by_s[0] if b.block_id in tbl), default=float("-inf"))
        return best if best > float("-inf") else None

    # Explicit deterministic regressions: single-digit & 9/0-ending seats without layouts
    cfg_walk = OptimizerConfig(profile=OptimizationProfile.MINIMAL_WALKING)
    sm1 = {
        "10_1": SeatMeta(seat_uid="10_1", carriage_no=10, seat_no="1", compartment_no=1),
        "10_2": SeatMeta(seat_uid="10_2", carriage_no=10, seat_no="2", compartment_no=1, seat_tags=["BIKE"]),
        "10_4": SeatMeta(seat_uid="10_4", carriage_no=10, seat_no="4", compartment_no=1),
        "10_5": SeatMeta(seat_uid="10_5", carriage_no=10, seat_no="5", compartment_no=1),
    }
    blks1 = generate_candidate_blocks({"10_1": [1, 0], "10_2": [0, 1], "10_4": [0, 0], "10_5": [0, 1]}, sm1, [60, 60])
    assert abs(_bf(blks1, [60, 60], cfg_walk) - find_optimal_path(blks1, ["A", "B", "C"], [60, 60], cfg_walk)[0]) < 1e-6

    sm2 = {
        "10_19": SeatMeta(seat_uid="10_19", carriage_no=10, seat_no="19", compartment_no=1),
        "10_18": SeatMeta(seat_uid="10_18", carriage_no=10, seat_no="18", compartment_no=1, seat_tags=["BIKE"]),
        "10_17": SeatMeta(seat_uid="10_17", carriage_no=10, seat_no="17", compartment_no=1),
    }
    blks2 = generate_candidate_blocks({"10_19": [1, 0], "10_18": [0, 1], "10_17": [0, 1]}, sm2, [60, 60])
    assert abs(_bf(blks2, [60, 60], cfg_walk) - find_optimal_path(blks2, ["A", "B", "C"], [60, 60], cfg_walk)[0]) < 1e-6

    # Large >16-seat fallback compartment (triggers tier1_bounded_cars safety path)
    sm3 = {
        f"10_{s}": SeatMeta(
            seat_uid=f"10_{s}", carriage_no=10, seat_no=str(s), compartment_no=1,
            seat_tags=["BIKE"] if s == 2 else [],
        )
        for s in range(1, 22)
    }
    am3 = {f"10_{s}": ([1, 0] if s == 1 else ([0, 1] if s in (2, 5, 19) else [0, 0])) for s in range(1, 22)}
    blks3 = generate_candidate_blocks(am3, sm3, [60, 60])
    assert abs(_bf(blks3, [60, 60], cfg_walk) - find_optimal_path(blks3, ["A", "B", "C"], [60, 60], cfg_walk)[0]) < 1e-6

    # 120 randomized adversarial trials
    rng = random.Random(12345)
    seat_pool = [
        (10, "1"), (10, "2"), (10, "5"), (10, "9"), (10, "10"),
        (10, "11"), (10, "13"), (10, "15"), (10, "17"), (10, "18"), (10, "19"),
        (10, "1A"), (10, "2B"), (11, "11"), (11, "13"), (12, "21"),
    ]
    for _ in range(120):
        n_seg = rng.randint(2, 5)
        durs_t = [rng.choice([0, 5, 15, 30, 60]) for _ in range(n_seg)]
        if sum(durs_t) == 0:
            durs_t[0] = 5
        cfg_t = OptimizerConfig(
            profile=rng.choice(list(OptimizationProfile)),
            p_base_transfer=rng.choice([0.0, 50.0, 1000.0]),
            wars_carriage_no=rng.choice([None, 11]),
            disconnected_carriages=rng.choice([[], [(10, 11)]]),
        )
        req = rng.choice([False, True])
        chosen = rng.sample(seat_pool, rng.randint(4, 10))
        sm = {
            f"{c}_{s}": SeatMeta(
                seat_uid=f"{c}_{s}", carriage_no=c, seat_no=s,
                compartment_no=rng.choice([None, 1, 2]),
                seat_tags=rng.choice([[], [], ["BIKE"], ["QUIET"]]),
            )
            for c, s in chosen
        }
        am = {uid: [rng.choice([0, 1]) for _ in range(n_seg)] for uid in sm}
        wl = None
        if rng.random() < 0.5:
            lay_seats = [
                {
                    "seat_no": s,
                    "x": rng.uniform(0, 200),
                    "y": rng.uniform(0, 100),
                    "compartment": rng.choice([None, 1, 2]),
                    "neighbors": [s2 for c2, s2 in chosen if c2 == 10 and s2 != s and rng.random() < 0.3],
                }
                for c, s in chosen if c == 10 and rng.random() < 0.5
            ]
            if lay_seats:
                wl = {"10": {"carriage_no": 10, "layout_type": "compartment", "seats": lay_seats}}
        co = rng.choice([None, [10, 11, 12], [12, 10, 11]])
        blks = generate_candidate_blocks(am, sm, durs_t)
        bf_r = _bf(blks, durs_t, cfg_t, req, wl, co)
        fa_r = find_optimal_path(blks, [f"S{i}" for i in range(n_seg + 1)], durs_t, cfg_t, require_at_least_one_seat=req, wagon_layouts=wl, carriage_order=co)
        assert (bf_r is None) == (fa_r is None)
        if bf_r is not None and fa_r is not None:
            assert abs(bf_r - fa_r[0]) < 1e-6


def test_web_ui_multicarriage_together_label_and_exclusions():
    html = (Path(__file__).resolve().parents[1] / "static" / "index.html").read_text(encoding="utf-8")

    # renderStrategies must handle multi-carriage W... seat strings without double-prefixing Wagon N
    strat_idx = html.index("function renderStrategies(")
    strat_end = html.index("function renderSpecialSeatIconSvg(", strat_idx)
    strat_block = html[strat_idx:strat_end]
    assert "String(step.seat_no || '').startsWith('AUTO')" in strat_block
    assert "String(step.seat_no || '').startsWith('W')" in strat_block
    assert "Miejsca: ${escapeHtml(step.seat_no)}" in strat_block

    # renderPurchaseInstructions must render Brak wag. buttons for every distinct carriage in stepSeatUids
    purch_idx = html.index("function renderPurchaseInstructions(")
    purch_end = html.index("function renderStrategies(", purch_idx)
    purch_block = html[purch_idx:purch_end]
    assert "distinctStepCarriages" in purch_block
    assert "carNosToExclude.forEach" in purch_block

    # Train cards must distinguish finished trains from still-running in-transit trains and delayed-waiting trains
    assert "Pociąg zakończył bieg" in html
    assert "function isTrainDelayedStillWaiting(" in html
    assert "isBeforeDesired || (isPastCutoff && !isDelayedStillWaiting)" in html


def test_parse_tp_connections_handles_selected_footable_row_and_regional_boundary():
    """
    Regression test for live rozklad-pkp.pl /pl/tp HTML:
    - The highlighted connection row has class="even selected footable-detail-show" (no tpOverview).
    - A preceding regional train row (R 67925 16:48 -> 19:20) must NEVER swallow the selected IC row
      (TLK 35100 17:00 -> 18:29 +10 min) or corrupt its times/delay.
    - 'alt="prognozowany planowy przyjazd pociągu"' inside odj. must NOT trigger the 'przyj' split,
      and arrival-only delay when departure is on time/unknown must NOT be attributed to departure.
    """
    from backend.app.scraper.schedule_scraper import parse_tp_connections_from_html

    sample_tp_html = """
    <table id="wyniki"><tbody>
      <tr class="odd tpOverview " id="focus_guiVCtrl_connection_detailsOut_select_C0-0">
        <td><small>przesiadki: 0 | czas przejazdu:&nbsp;1:18&nbsp;|</small></td>
        <td><p class="row"><span>odj.</span><span>16:21</span><img src="/hafas-res/img/rt_on_time.gif" alt="prognozowany planowy przyjazd pociągu"></p>
            <p class="row"><span>przyj.</span><span>17:39</span><span class="rtinfo">ok.&nbsp;+15&nbsp;min.</span></p></td>
        <td><img alt="EIC 6110"></td>
      </tr>
      <tr class="even tpOverview " id="focus_guiVCtrl_connection_detailsOut_select_C0-1">
        <td><small>przesiadki: 0 | czas przejazdu:&nbsp;2:32&nbsp;|</small></td>
        <td><p class="row"><span>odj.</span><span>16:48</span></p>
            <p class="row"><span>przyj.</span><span>19:20</span></p></td>
        <td><img alt="R  67925"></td>
      </tr>
      <tr class="odd selected  footable-detail-show" id="focus_guiVCtrl_connection_detailsOut_select_C0-2">
        <td><small>przesiadki: 0 | czas przejazdu:&nbsp;1:29&nbsp;|</small></td>
        <td><p class="row"><span>odj.</span><span>17:00</span><span class="rtinfo">ok.&nbsp;+10&nbsp;min.</span></p>
            <p class="row"><span>przyj.</span><span>18:29</span><span class="rtinfo">ok.&nbsp;+5&nbsp;min.</span></p></td>
        <td><img alt="TLK35100"></td>
      </tr>
      <tr class="even tpOverview " id="focus_guiVCtrl_connection_detailsOut_select_C0-3">
        <td><small>przesiadki: 0 | czas przejazdu:&nbsp;1:29&nbsp;|</small></td>
        <td><p class="row"><span>odj.</span><span>9:05</span><span class="prognosis"></span></p>
            <p class="row"><span>przyj.</span><span>10:34</span><span class="rtinfo">ok.&nbsp;+20&nbsp;min.</span></p></td>
        <td><img alt="IC 37116"></td>
      </tr>
    </tbody></table>
    """
    trains, all_deps = parse_tp_connections_from_html(sample_tp_html)
    assert len(all_deps) == 4  # includes regional R 67925 for adaptive gap probing
    assert [t["train_number"] for t in trains] == ["EIC 6110", "TLK 35100", "IC 37116"]

    eic, tlk, ic = trains
    # EIC 6110: on time at departure despite alt="...przyjazd..." and +15 min at arrival
    assert eic["departure"] == "16:21"
    assert eic["delay_minutes"] == 0

    # TLK 35100: selected row extracted cleanly with its OWN 17:00->18:29 (1:29) times, NOT R 67925's 16:48!
    assert tlk["departure"] == "17:00"
    assert tlk["arrival"] == "18:29"
    assert tlk["duration"] == "1:29"
    assert tlk["delay_minutes"] == 10

    # IC 37116: single-digit hour padded to 09:05, arrival-only +20 min NOT attributed to departure
    assert ic["departure"] == "09:05"
    assert ic["arrival"] == "10:34"
    assert ic["delay_minutes"] is None


@pytest.mark.asyncio
async def test_live_train_scanner_runs_remaining_open_segments_before_past_cutoff_when_seed_sold_out():
    """
    Regression test for delayed/in-transit trains when the first sellable seed segment is SOLD_OUT:
    - Segments 0 and 1 are past PKP e-IC 5-min sales cutoff (travel_date in the past).
    - Segment 2 (seed_idx=2) is future/sellable but SOLD_OUT, so _direct_grm_session stays None.
    - Segment 3 is future/sellable and captures _direct_grm_session.
    Remaining open segment 3 MUST finish before past-cutoff segments 0 and 1 run, so segments 0 and 1
    resolve via Direct GRM instead of hitting Playwright search and failing with SCRAPE_ERROR.
    """
    # Past date for stops 0, 1 (day_offset=0 -> 2020-01-01) and far-future for stops 2, 3, 4 (day_offset=4000 -> ~2030)
    mock_stops = [
        StationStop(seq=0, eva_code="5100069", name="Wrocław Główny", arrival_min=0, departure_min=0, departure_time="10:00", arrival_time="10:00", day_offset=0),
        StationStop(seq=1, eva_code="5100046", name="Opole Główne", arrival_min=50, departure_min=52, arrival_time="10:50", departure_time="10:52", day_offset=0),
        StationStop(seq=2, eva_code="5100007", name="Częstochowa", arrival_min=110, departure_min=112, arrival_time="11:50", departure_time="11:52", day_offset=4000),
        StationStop(seq=3, eva_code="5100024", name="Koluszki", arrival_min=170, departure_min=172, arrival_time="12:50", departure_time="12:52", day_offset=4000),
        StationStop(seq=4, eva_code="5100065", name="Warszawa Centralna", arrival_min=230, departure_min=230, arrival_time="13:50", departure_time="13:50", day_offset=4000),
    ]
    epa_lookup = {
        "5100069": "5100126",
        "5100046": "5100083",
        "5100007": "5100014",
        "5100024": "5100047",
        "5100065": "5100136",
    }

    scanner = LiveTrainScanner(headless=True)
    pw_calls = []
    direct_calls = []

    async def mock_pw_scan(**kwargs):
        pair = (kwargs["from_station"], kwargs["to_station"])
        pw_calls.append(pair)
        if pair == ("Częstochowa", "Koluszki"):
            # First open seed segment is SOLD_OUT -> no GRM session captured
            raise GraphicReservationUnavailableError("BRAK_MIEJSC_KLASA_2")
        if pair == ("Koluszki", "Warszawa Centralna"):
            # Second open segment captures GRM session
            await asyncio.sleep(0.05)
            scanner.scraper._direct_grm_session = {
                "template": {"host": "https://api-gateway.intercity.pl", "category": "IC", "train_no": "61100"},
                "use_v2": True,
                "parlament": "false",
                "headers": {"api_key": "seeded-from-seg-3"},
            }
            return {"11": ["51"]}
        # Past-cutoff segments would fail in Playwright search if reached before Direct GRM is seeded
        raise GraphicReservationUnavailableError("SCRAPE_ERROR: Nie znaleziono pociągu")

    async def mock_direct_grm(**kwargs):
        pair = (kwargs["from_station"], kwargs["to_station"])
        direct_calls.append(pair)
        return {"11": ["55"]}, False

    scanner.scraper.scan_segment = AsyncMock(side_effect=mock_pw_scan)
    scanner.scraper.scan_segment_via_direct_grm = AsyncMock(side_effect=mock_direct_grm)

    with patch("backend.app.scraper.ebilet_seat_scraper.resolve_real_route", return_value=mock_stops), \
         patch("backend.app.scraper.ebilet_seat_scraper.filter_and_merge_stops", return_value=mock_stops), \
         patch("backend.app.scraper.ebilet_seat_scraper.get_station_epa_map", return_value=epa_lookup), \
         patch("backend.app.scraper.ebilet_seat_scraper.async_playwright") as mock_pw:
        mock_browser = AsyncMock()
        mock_ctx = AsyncMock()
        mock_page = MagicMock()
        mock_page.goto = AsyncMock()
        mock_page.close = AsyncMock()
        mock_page.add_init_script = AsyncMock()
        mock_page.route = AsyncMock()
        mock_page.set_default_timeout = MagicMock()
        mock_browser.new_context.return_value = mock_ctx
        mock_ctx.new_page.return_value = mock_page
        mock_ctx.storage_state = AsyncMock(return_value={})
        mock_pw_inst = AsyncMock()
        mock_pw_inst.chromium.launch.return_value = mock_browser
        mock_pw.return_value.__aenter__.return_value = mock_pw_inst

        full_map = await scanner.scan_full_train(
            from_station="Wrocław Główny",
            to_station="Warszawa Centralna",
            travel_date="2020-01-01",
            train_number="IC 61100",
            fast_path=True,
        )

    assert len(full_map.segments) == 4
    # Seed segment 2 was SOLD_OUT; segment 3 captured GRM session; past segments 0 & 1 resolved via Direct GRM!
    assert full_map.segments[0].status == "OK"
    assert full_map.segments[0].carriages == {"11": ["55"]}
    assert full_map.segments[1].status == "OK"
    assert full_map.segments[1].carriages == {"11": ["55"]}
    assert full_map.segments[2].status == "SOLD_OUT"
    assert full_map.segments[3].status == "OK"
    assert ("Wrocław Główny", "Opole Główne") in direct_calls
    assert ("Opole Główne", "Częstochowa") in direct_calls
    assert ("Wrocław Główny", "Opole Główne") not in pw_calls
    assert ("Opole Główne", "Częstochowa") not in pw_calls


def test_web_ui_midnight_cutoff_in_transit_chips_and_non_grm_notice():
    html = (Path(__file__).resolve().parents[1] / "static" / "index.html").read_text(encoding="utf-8")
    # Midnight-safe UTC timestamp comparison in isStopCutoffPassed
    assert "Date.UTC(dParts[0], dParts[1] - 1, dParts[2], hh, mm, 0)" in html
    # Running delayed/in-transit trains keep past stops clickable for Direct GRM
    assert "const stopClickable = !isPastStop || stillRunning;" in html
    # Request-sequence guard prevents stale route responses from overwriting newer selections
    assert "let latestRouteFetchSeq = 0;" in html
    # Non-GRM 7-8 passenger Uwaga: note renders as amber notice, not green numbered ticket step
    assert "if (!step && /^Uwaga:/i.test(String(instr).trim()))" in html





