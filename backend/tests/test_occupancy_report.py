"""Offline unit tests for backend.scripts.generate_occupancy_report."""

from backend.scripts.generate_occupancy_report import (
    TrainOccupancyRecord,
    build_arg_parser,
    render_markdown_report,
    summarize_results,
)


def _rec(**overrides) -> TrainOccupancyRecord:
    base = dict(
        train_number="IC 61124",
        origin="Wrocław Główny",
        destination="Warszawa Centralna",
        date="2027-01-08",
        departure_time="15:23",
        segments_total=10,
        total_duration_min=240,
        full_route_single_seat=False,
        segmented_100pct_seated=True,
        best_transfers=1,
        best_standing_min=0,
        seated_pct=100.0,
        error=None,
    )
    base.update(overrides)
    return TrainOccupancyRecord(**base)


def test_summarize_results_computes_rescue_rates():
    records = [
        _rec(train_number="IC 1", full_route_single_seat=True, segmented_100pct_seated=False, best_transfers=0),
        _rec(train_number="IC 2", full_route_single_seat=False, segmented_100pct_seated=True, best_transfers=1, seated_pct=100.0),
        _rec(train_number="IC 3", full_route_single_seat=False, segmented_100pct_seated=True, best_transfers=2, seated_pct=100.0),
        _rec(train_number="IC 4", full_route_single_seat=False, segmented_100pct_seated=False, best_transfers=1, best_standing_min=25, seated_pct=89.6),
        _rec(train_number="IC 5", full_route_single_seat=False, segmented_100pct_seated=False, best_transfers=1, best_standing_min=120, seated_pct=50.0),
        _rec(train_number="IC 6", error="timeout", segments_total=0),
    ]
    summary = summarize_results(records, "2027-01-08")

    assert summary.total_scanned == 6
    assert summary.successful_scans == 5
    assert summary.direct_available_count == 1
    assert summary.sold_out_direct_count == 4
    assert summary.rescued_100pct_count == 2
    assert summary.rescued_100pct_pct == 50.0
    assert summary.rescued_80pct_plus_count == 3
    assert summary.rescued_80pct_plus_pct == 75.0
    assert summary.avg_transfers_when_rescued == 1.5


def test_summarize_results_handles_zero_sold_out():
    records = [
        _rec(train_number="IC 10", full_route_single_seat=True, segmented_100pct_seated=False, best_transfers=0),
    ]
    summary = summarize_results(records, "2027-01-08")
    assert summary.sold_out_direct_count == 0
    assert summary.rescued_100pct_pct == 0.0
    assert summary.avg_transfers_when_rescued == 0.0


def test_render_markdown_report_contains_table_and_source():
    records = [
        _rec(train_number="IC 61124"),
        _rec(train_number="IC 99999", error="network"),
    ]
    summary = summarize_results(records, "2027-01-08")
    md = render_markdown_report(summary, records)

    assert "Raport dostępności miejsc PKP Intercity (2027-01-08)" in md
    assert "| IC 61124 |" in md
    assert "| IC 99999 |" in md
    assert "https://siadaicie.pl" in md


def test_arg_parser_defaults():
    args = build_arg_parser().parse_args(["--date", "2027-01-08", "--max-per-route", "2"])
    assert args.date == "2027-01-08"
    assert args.max_per_route == 2
    assert args.time == "14:00"
