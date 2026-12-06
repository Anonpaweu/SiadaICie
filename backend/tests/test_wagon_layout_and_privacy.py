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
    layout = synthesize_fallback_wagon_layout(carriage_no=7, seat_numbers=["81", "85", "92"])
    assert layout["carriage_no"] == 7
    assert layout["source"] == "synthesized"
    assert layout["layout_type"] == "compartment"
    by_no = {s["seat_no"]: s for s in layout["seats"]}
    assert "81" in by_no and "85" in by_no and "92" in by_no
    assert "85" in by_no["81"]["neighbors"]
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
    # Compartment 7: only 71 is free (neighbor 75 occupied)
    # Compartment 8: 81 and 85 are both free (neighbors free, though compartment not fully empty)
    avail = {
        "5_71": [1, 1],
        "5_81": [1, 1],
        "5_85": [1, 1],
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
    assert step.seat_uid in ("5_81", "5_85")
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
    # Segment 1: W7 m51+m55 (adjacent!) + W5 m21 (alone)
    # Segment 2: W8 m31+m35 (adjacent!) + W7 m51 (alone) + W5 m21 (alone)
    # In TOGETHER mode: pair prefers sitting together W7(51,55) -> W8(31,35) or similar grouped seats.
    # In SPLIT_ALLOWED mode: Person 1 takes W7 m51 (0 transfers!), Person 2 takes W5 m21 (0 transfers!).
    raw_text = (
        "Wrocław - Opole 10:00\n"
        "W7 m51/m55\n"
        "W5 m21\n\n"
        "Opole - Warszawa 11:00\n"
        "W8 m31/m35\n"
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
