"""Unit and API tests for GRM wagon layout extraction, fallback synthesis, and MAX_PRIVACY profile."""
from fastapi.testclient import TestClient

from backend.app.main import app
from backend.app.models.domain import OptimizationProfile
from backend.app.optimizer.solver import OptimizerConfig, SeatMeta, solve_top_strategies
from backend.app.scraper.grm_parser import parse_grm_wagon_layout, synthesize_fallback_wagon_layout


SAMPLE_COMPARTMENT_SVG = """
<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 400 180">
  <g aria-label="Miejsce 81 klasa 2 okno wolne" data-class="second class">
    <rect x="40" y="20" width="24" height="24" />
    <text x="52" y="36">81</text>
  </g>
  <g aria-label="Miejsce 85 klasa 2 wolne" data-class="second class">
    <rect x="40" y="56" width="24" height="24" />
    <text x="52" y="72">85</text>
  </g>
  <g aria-label="Miejsce 83 klasa 2 korytarz zajęte" data-class="second class">
    <rect x="40" y="92" width="24" height="24" />
    <text x="52" y="108">83</text>
  </g>
  <g aria-label="Miejsce 82 klasa 2 okno zajęte" data-class="second class">
    <rect x="84" y="20" width="24" height="24" />
    <text x="96" y="36">82</text>
  </g>
  <g aria-label="Miejsce 86 klasa 2 wolne" data-class="second class">
    <rect x="84" y="56" width="24" height="24" />
    <text x="96" y="72">86</text>
  </g>
  <g aria-label="Miejsce 84 klasa 2 korytarz zajęte" data-class="second class">
    <rect x="84" y="92" width="24" height="24" />
    <text x="96" y="108">84</text>
  </g>
  <g aria-label="Miejsce 11 klasa 1 okno wolne" data-class="first class">
    <rect x="200" y="20" width="24" height="24" />
    <text x="212" y="36">11</text>
  </g>
</svg>
"""


def test_parse_grm_wagon_layout_extracts_free_and_occupied_with_neighbors():
    layout = parse_grm_wagon_layout(SAMPLE_COMPARTMENT_SVG, ticket_class=2, carriage_no=5)
    assert layout is not None
    assert layout["carriage_no"] == 5
    assert layout["source"] == "grm_svg"
    assert layout["layout_type"] == "compartment"
    assert layout["view_box"]["width"] == 400.0
    assert layout["view_box"]["height"] == 180.0

    seat_nos = [s["seat_no"] for s in layout["seats"]]
    # Must include BOTH free (81, 85, 86) AND occupied (82, 83, 84), and exclude class 1 (11)
    assert seat_nos == ["81", "82", "83", "84", "85", "86"]

    by_no = {s["seat_no"]: s for s in layout["seats"]}
    assert by_no["81"]["x"] == 52.0
    assert by_no["81"]["y"] == 32.0
    assert by_no["81"]["compartment"] == 8
    assert "WINDOW" in by_no["81"]["tags"]
    # Seat 81 is directly adjacent to 85 (dy=36) and across from 82 (dx=44)
    assert "85" in by_no["81"]["neighbors"]
    assert layout["corridor"]["position"] in ("bottom", "top")


def test_parse_grm_wagon_layout_detects_open_saloon_with_central_aisle_even_without_9_or_0():
    # Mimics PKP open-saloon car (e.g. Wagon 7 on Wrocław-Warszawa) with 4 Y rows (2 top + central aisle + 2 bottom)
    # and seat numbers 11..18 (no digits 9 or 0!)
    open_svg = """
    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 300 220">
      <g aria-label="Miejsce 15 klasa 2 okno wolne" data-class="second class"><rect x="40" y="20" width="24" height="24" /><text x="52" y="36">15</text></g>
      <g aria-label="Miejsce 17 klasa 2 korytarz zajęte" data-class="second class"><rect x="40" y="52" width="24" height="24" /><text x="52" y="68">17</text></g>
      <g aria-label="Miejsce 13 klasa 2 korytarz zajęte" data-class="second class"><rect x="40" y="128" width="24" height="24" /><text x="52" y="144">13</text></g>
      <g aria-label="Miejsce 11 klasa 2 okno wolne" data-class="second class"><rect x="40" y="160" width="24" height="24" /><text x="52" y="176">11</text></g>
      <g aria-label="Miejsce 16 klasa 2 okno stolik wolne" data-class="second class"><rect x="96" y="20" width="24" height="24" /><text x="108" y="36">16</text></g>
      <g aria-label="Miejsce 14 klasa 2 korytarz stolik wolne" data-class="second class"><rect x="96" y="52" width="24" height="24" /><text x="108" y="68">14</text></g>
      <g aria-label="Miejsce 18 klasa 2 korytarz wolne" data-class="second class"><rect x="96" y="128" width="24" height="24" /><text x="108" y="144">18</text></g>
      <g aria-label="Miejsce 12 klasa 2 okno zajęte" data-class="second class"><rect x="96" y="160" width="24" height="24" /><text x="108" y="176">12</text></g>
    </svg>
    """
    layout = parse_grm_wagon_layout(open_svg, ticket_class=2, carriage_no=7)
    assert layout is not None
    assert layout["layout_type"] == "open"
    assert layout["corridor"]["position"] == "middle"
    by_no = {s["seat_no"]: s for s in layout["seats"]}
    # Neighbor of 15 is 17 (same side of aisle), NOT 13 (across aisle)
    assert by_no["15"]["neighbors"] == ["17"]
    assert by_no["11"]["neighbors"] == ["13"]


def test_synthesize_fallback_wagon_layout_builds_horizontal_compartments():
    layout = synthesize_fallback_wagon_layout(carriage_no=7, seat_numbers=["81", "83", "85", "92"])
    assert layout["carriage_no"] == 7
    assert layout["source"] == "synthesized"
    assert layout["layout_type"] == "compartment"
    by_no = {s["seat_no"]: s for s in layout["seats"]}
    assert "81" in by_no and "83" in by_no and "85" in by_no and "92" in by_no
    # Standard UIC 580: 5,6 = window (top row), 3,4 = middle, 1,2 = aisle (bottom row)
    assert "WINDOW" in by_no["85"]["tags"]
    assert "WINDOW" in by_no["86"]["tags"]
    assert "AISLE" in by_no["81"]["tags"]
    assert "AISLE" in by_no["82"]["tags"]
    assert "WINDOW" not in by_no["83"]["tags"] and "AISLE" not in by_no["83"]["tags"]
    assert by_no["85"]["y"] < by_no["83"]["y"] < by_no["81"]["y"]
    assert "83" in by_no["81"]["neighbors"]
    assert "83" in by_no["85"]["neighbors"]
    assert set(by_no["83"]["neighbors"]) == {"81", "85"}
    # Compartment 9 sits to the right of compartment 8 (horizontal)
    assert by_no["92"]["x"] > by_no["81"]["x"]


def test_max_privacy_prefers_empty_compartment_and_never_stands():
    # Carriage 5: compartment 7 has ONLY seat 71 free (crowded); compartment 8 has ALL 6 seats free (empty!)
    avail = {
        "5_71": [1, 1],
        "5_81": [1, 1],
        "5_82": [1, 1],
        "5_83": [1, 1],
        "5_84": [1, 1],
        "5_85": [1, 1],
        "5_86": [1, 1],
    }
    meta = {
        uid: SeatMeta(seat_uid=uid, carriage_no=5, seat_no=uid.split("_")[1], compartment_no=int(uid.split("_")[1]) // 10)
        for uid in avail
    }
    stations = ["Koluszki", "Piotrków", "Opole"]
    durations = [30, 60]

    cfg = OptimizerConfig(profile=OptimizationProfile.MAX_PRIVACY)
    strategies = solve_top_strategies(avail, meta, stations, durations, config=cfg, top_k=2)
    assert strategies
    top = strategies[0]
    assert top.total_standing_min == 0
    assert top.transfers_count == 0
    assert top.steps[0].compartment == 8
    assert top.steps[0].compartment_free_ratio == 1.0
    assert top.steps[0].privacy_label == "Pusty przedział"


def test_max_privacy_prefers_free_neighbor_over_crowded_seat():
    # UIC 580 compartment: 71 is aisle (neighbor 73 occupied); 85 (window) and 83 (middle) are adjacent and both free
    avail = {
        "5_71": [1, 1],
        "5_85": [1, 1],
        "5_83": [1, 1],
    }
    meta = {
        uid: SeatMeta(seat_uid=uid, carriage_no=5, seat_no=uid.split("_")[1], compartment_no=int(uid.split("_")[1]) // 10)
        for uid in avail
    }
    stations = ["A", "B", "C"]
    durations = [40, 40]

    cfg = OptimizerConfig(profile=OptimizationProfile.MAX_PRIVACY)
    strategies = solve_top_strategies(avail, meta, stations, durations, config=cfg, top_k=1)
    assert strategies
    step = strategies[0].steps[0]
    assert step.seat_uid == "5_85"
    assert step.adjacent_free_ratio == 1.0
    assert step.privacy_label == "Wolne miejsce obok"


def test_api_optimize_from_text_and_recompute_return_wagon_layouts_and_max_privacy():
    client = TestClient(app)
    raw_text = (
        "Koluszki - Piotrków 14:45\n"
        "W5 m81/m82/m83/m84/m85/m86\n"
        "W3 m71\n\n"
        "Piotrków - Radomsko 15:12\n"
        "W5 m81/m82/m83/m84/m85/m86\n"
        "W3 m71\n"
    )
    res = client.post(
        "/api/v1/optimize-from-text",
        json={"raw_text": raw_text, "profile": "MAX_PRIVACY"},
    )
    assert res.status_code == 200
    body = res.json()
    assert "wagon_layouts" in body
    assert "5" in body["wagon_layouts"]
    assert "3" in body["wagon_layouts"]
    assert body["carriage_order"] == [3, 5]
    assert body["strategies"][0]["steps"][0]["carriage_no"] == 5
    assert body["strategies"][0]["steps"][0]["privacy_label"] == "Pusty przedział"

    # Recompute with MAX_PRIVACY preserves wagon_layouts
    rec = client.post("/api/v1/recompute", json={"profile": "MAX_PRIVACY"})
    assert rec.status_code == 200
    rec_body = rec.json()
    assert "5" in rec_body["wagon_layouts"]
    assert rec_body["strategies"][0]["steps"][0]["privacy_label"] == "Pusty przedział"


def test_group_mode_together_vs_split_allowed_for_2_passengers():
    client = TestClient(app)
    # UIC 580 adjacent pairs: 51+53 (aisle+middle), 31+33 (aisle+middle)
    # Segment 1: W7 m51+m53 (adjacent!) + W5 m21 (alone)
    # Segment 2: W8 m31+m33 (adjacent!) + W7 m51 (alone) + W5 m21 (alone)
    # In TOGETHER mode: pair prefers sitting together W7(51,53) -> W8(31,33) or similar grouped seats.
    # In SPLIT_ALLOWED mode: Person 1 takes W7 m51 (0 transfers!), Person 2 takes W5 m21 (0 transfers!).
    raw_text = (
        "Wrocław - Opole 10:00\n"
        "W7 m51/m53\n"
        "W5 m21\n\n"
        "Opole - Warszawa 11:00\n"
        "W8 m31/m33\n"
        "W7 m51\n"
        "W5 m21\n"
    )

    res_together = client.post(
        "/api/v1/optimize-from-text",
        json={"raw_text": raw_text, "profile": "BALANCED", "passenger_count": 2, "group_mode": "TOGETHER"},
    )
    assert res_together.status_code == 200
    b_tog = res_together.json()
    assert b_tog["passenger_count"] == 2
    assert b_tog["group_mode"] == "TOGETHER"
    assert b_tog["strategies"]
    top_tog = b_tog["strategies"][0]
    assert len(top_tog["passenger_plans"]) == 2
    assert top_tog["steps"][0]["proximity_label"] == "Obok siebie"

    res_split = client.post(
        "/api/v1/recompute",
        json={"profile": "BALANCED", "passenger_count": 2, "group_mode": "SPLIT_ALLOWED"},
    )
    assert res_split.status_code == 200
    b_spl = res_split.json()
    assert b_spl["passenger_count"] == 2
    assert b_spl["group_mode"] == "SPLIT_ALLOWED"
    top_spl = b_spl["strategies"][0]
    assert top_spl["transfers_count"] == 0
    assert top_spl["total_standing_min"] == 0
    assert len(top_spl["passenger_plans"]) == 2
    # Disjoint seats for the 2 passengers
    p1_seat = top_spl["passenger_plans"][0]["steps"][0]["seat_uid"]
    p2_seat = top_spl["passenger_plans"][1]["steps"][0]["seat_uid"]
    assert p1_seat != p2_seat
    assert {p1_seat, p2_seat} == {"7_51", "5_21"}


def test_group_mode_rejects_over_8_passengers():
    client = TestClient(app)
    res = client.post(
        "/api/v1/recompute",
        json={"profile": "BALANCED", "passenger_count": 9, "group_mode": "TOGETHER"},
    )
    assert res.status_code == 422


def test_availability_map_to_matrix_resolves_layout_derived_compartments():
    from backend.app.engine.availability_parser import availability_map_to_matrix
    from backend.app.models.domain import FullTrainAvailabilityMap, SegmentAvailabilityMap

    avail_map = FullTrainAvailabilityMap(
        train_number="IC 1644",
        travel_date="2026-12-24",
        wagon_layouts={
            "11": {
                "carriage_no": 11,
                "layout_type": "open",
                "seats": [
                    {"seat_no": "89", "x": 120.0, "y": 40.0, "compartment": 4, "neighbors": ["85"], "tags": []},
                    {"seat_no": "85", "x": 120.0, "y": 76.0, "compartment": 4, "neighbors": ["89"], "tags": []},
                ],
            }
        },
        segments=[
            SegmentAvailabilityMap(
                segment_index=0,
                from_station="Opole Główne",
                to_station="Lubliniec",
                carriages={"11": ["89"]},
            ),
            SegmentAvailabilityMap(
                segment_index=1,
                from_station="Lubliniec",
                to_station="Koluszki",
                carriages={"11": ["85"]},
            ),
        ],
    )
    avail, meta, stations, durations = availability_map_to_matrix(avail_map)
    assert stations == ["Opole Główne", "Lubliniec", "Koluszki"]
    assert len(durations) == 2
    assert meta["11_89"].compartment_no == 4
    assert meta["11_85"].compartment_no == 4
    assert avail["11_89"] == [1, 0]
    assert avail["11_85"] == [0, 1]


def test_calculate_transfer_penalty_same_carriage_ceiling_and_carriage_order():
    from backend.app.optimizer.solver import calculate_transfer_penalty

    cfg = OptimizerConfig(profile=OptimizationProfile.BALANCED)
    s_11_11 = SeatMeta(seat_uid="11_11", carriage_no=11, seat_no="11", compartment_no=1)
    s_11_91 = SeatMeta(seat_uid="11_91", carriage_no=11, seat_no="91", compartment_no=9)
    s_10_65 = SeatMeta(seat_uid="10_65", carriage_no=10, seat_no="65", compartment_no=6)
    s_14_11 = SeatMeta(seat_uid="14_11", carriage_no=14, seat_no="11", compartment_no=1)

    # Same-carriage, max-compartment separation must stay <= base + 65.0 (< base + 100.0)
    pen_far_same_car = calculate_transfer_penalty(s_11_11, s_11_91, False, cfg)
    assert cfg.p_base_transfer + 40.0 <= pen_far_same_car <= cfg.p_base_transfer + 65.0
    assert pen_far_same_car < calculate_transfer_penalty(s_11_11, s_10_65, False, cfg)

    # With carriage_order [11, 14, 10], 11 -> 14 (delta=1) is cheaper than 11 -> 10 (delta=2)
    pen_11_14 = calculate_transfer_penalty(s_11_11, s_14_11, False, cfg, carriage_order=[11, 14, 10])
    pen_11_10 = calculate_transfer_penalty(s_11_11, s_10_65, False, cfg, carriage_order=[11, 14, 10])
    assert pen_11_14 < pen_11_10
