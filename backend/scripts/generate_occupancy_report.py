"""Generate an anonymized PKP Intercity peak-occupancy mini-report for data citations.

Usage (from repository root):
    .\\venv\\Scripts\\python.exe -m backend.scripts.generate_occupancy_report --date 2027-01-08 --time 14:00 --max-per-route 3

Strictly read-only toward PKP e-IC. Scans selected trains via LiveTrainScanner
and outputs JSON + Markdown summaries showing how many "sold-out" trains still
have 100% seated multi-ticket itineraries.
"""

from __future__ import annotations

import argparse
import asyncio
import json
from dataclasses import asdict, dataclass
from datetime import datetime, timedelta
from pathlib import Path
from typing import Iterable, List, Optional, Sequence, Tuple

from backend.app.optimizer.solver import SeatFilterPrefs, find_optimal_path
from backend.app.scraper.ebilet_seat_scraper import LiveTrainScanner
from backend.app.scraper.schedule_scraper import (
    fetch_live_train_connections,
    resolve_real_route,
)

DEFAULT_CORRIDORS: Tuple[Tuple[str, str], ...] = (
    ("Warszawa Centralna", "Wrocław Główny"),
    ("Warszawa Centralna", "Kraków Główny"),
    ("Warszawa Centralna", "Gdańsk Główny"),
    ("Warszawa Centralna", "Poznań Główny"),
    ("Warszawa Centralna", "Katowice"),
    ("Kraków Główny", "Wrocław Główny"),
)


@dataclass
class TrainOccupancyRecord:
    train_number: str
    origin: str
    destination: str
    date: str
    departure_time: str
    segments_total: int
    total_duration_min: int
    full_route_single_seat: bool
    segmented_100pct_seated: bool
    best_transfers: Optional[int]
    best_standing_min: int
    seated_pct: float
    error: Optional[str] = None


@dataclass
class OccupancySummary:
    date: str
    total_scanned: int
    successful_scans: int
    direct_available_count: int
    sold_out_direct_count: int
    rescued_100pct_count: int
    rescued_80pct_plus_count: int
    rescued_100pct_pct: float
    rescued_80pct_plus_pct: float
    avg_transfers_when_rescued: float


def summarize_results(records: Sequence[TrainOccupancyRecord], date_str: str) -> OccupancySummary:
    valid = [r for r in records if not r.error and r.segments_total > 0]
    direct_ok = [r for r in valid if r.full_route_single_seat]
    sold_out_direct = [r for r in valid if not r.full_route_single_seat]
    rescued_100 = [r for r in sold_out_direct if r.segmented_100pct_seated]
    rescued_80 = [r for r in sold_out_direct if r.seated_pct >= 80.0]

    so_n = len(sold_out_direct)
    pct_100 = round((len(rescued_100) / so_n) * 100.0, 1) if so_n else 0.0
    pct_80 = round((len(rescued_80) / so_n) * 100.0, 1) if so_n else 0.0
    avg_tr = (
        round(
            sum(r.best_transfers or 0 for r in rescued_100) / len(rescued_100),
            2,
        )
        if rescued_100
        else 0.0
    )

    return OccupancySummary(
        date=date_str,
        total_scanned=len(records),
        successful_scans=len(valid),
        direct_available_count=len(direct_ok),
        sold_out_direct_count=so_n,
        rescued_100pct_count=len(rescued_100),
        rescued_80pct_plus_count=len(rescued_80),
        rescued_100pct_pct=pct_100,
        rescued_80pct_plus_pct=pct_80,
        avg_transfers_when_rescued=avg_tr,
    )


def render_markdown_report(
    summary: OccupancySummary,
    records: Sequence[TrainOccupancyRecord],
) -> str:
    lines: List[str] = [
        f"# Raport dostępności miejsc PKP Intercity ({summary.date})",
        "",
        "## Najważniejsze wnioski",
        f"- Przeskanowano **{summary.successful_scans}** pociągów PKP Intercity (łącznie prób: {summary.total_scanned}).",
        f"- W **{summary.sold_out_direct_count}** pociągach e-IC nie miało pojedynczego wolnego fotela na 100% trasy.",
        f"- W **{summary.rescued_100pct_count} z {summary.sold_out_direct_count}** tych „wyprzedanych” pociągów (**{summary.rescued_100pct_pct}%**) dało się przejechać **100% trasy na siedząco** dzięki podziałowi odcinkowemu (średnio {summary.avg_transfers_when_rescued} przesiadki między fotelami).",
        f"- W **{summary.rescued_80pct_plus_count} z {summary.sold_out_direct_count}** (**{summary.rescued_80pct_plus_pct}%**) dało się spędzić na siedząco co najmniej 80% czasu przejazdu.",
        "",
        "## Zestawienie pociągów",
        "",
        "| Pociąg | Relacja | Odjazd | Odcinki | Bezpośredni fotel | 100% z podziałem | Przesiadki | Stanie (min) | Siedząco (%) |",
        "|---|---|---|---:|---|---|---:|---:|---:|",
    ]
    for r in records:
        if r.error:
            lines.append(
                f"| {r.train_number} | {r.origin} -> {r.destination} | {r.departure_time} | {r.segments_total} | błąd | błąd | - | - | - |"
            )
            continue
        direct_txt = "Tak" if r.full_route_single_seat else "Brak"
        split_txt = "Tak" if r.segmented_100pct_seated else ("Niepotrzebne" if r.full_route_single_seat else "Nie")
        tr_txt = "-" if r.best_transfers is None else str(r.best_transfers)
        lines.append(
            f"| {r.train_number} | {r.origin} -> {r.destination} | {r.departure_time} | {r.segments_total} | {direct_txt} | {split_txt} | {tr_txt} | {r.best_standing_min} | {r.seated_pct:.1f}% |"
        )
    lines.append("")
    lines.append("Źródło danych: skan na żywo oficjalnych mapek wagonów PKP e-IC wykonany narzędziem open-source SiadaICie (https://siadaicie.pl).")
    return "\n".join(lines) + "\n"


def evaluate_scanned_train(
    train_number: str,
    origin: str,
    destination: str,
    date_str: str,
    departure_time: str,
    segments: Sequence[object],
    availability_map: dict,
) -> TrainOccupancyRecord:
    total_dur = sum(max(1, int(getattr(s, "duration_minutes", 1))) for s in segments)
    prefs = SeatFilterPrefs()
    try:
        strategy = find_optimal_path(list(segments), availability_map, seat_prefs=prefs)
    except Exception as exc:
        return TrainOccupancyRecord(
            train_number=train_number,
            origin=origin,
            destination=destination,
            date=date_str,
            departure_time=departure_time,
            segments_total=len(segments),
            total_duration_min=total_dur,
            full_route_single_seat=False,
            segmented_100pct_seated=False,
            best_transfers=None,
            best_standing_min=total_dur,
            seated_pct=0.0,
            error=str(exc),
        )

    standing = int(getattr(strategy, "total_standing_minutes", total_dur))
    transfers = int(getattr(strategy, "transfers_count", 0))
    seated_pct = round(max(0.0, min(100.0, ((total_dur - standing) / max(1, total_dur)) * 100.0)), 1)
    direct_ok = standing == 0 and transfers == 0
    segmented_ok = standing == 0 and transfers >= 1

    return TrainOccupancyRecord(
        train_number=train_number,
        origin=origin,
        destination=destination,
        date=date_str,
        departure_time=departure_time,
        segments_total=len(segments),
        total_duration_min=total_dur,
        full_route_single_seat=direct_ok,
        segmented_100pct_seated=segmented_ok,
        best_transfers=transfers,
        best_standing_min=standing,
        seated_pct=seated_pct,
    )


async def run_live_scan(
    corridors: Iterable[Tuple[str, str]],
    date_str: str,
    time_str: str,
    max_per_route: int,
    delay_seconds: float,
) -> List[TrainOccupancyRecord]:
    scanner = LiveTrainScanner(ttl_seconds=0)
    records: List[TrainOccupancyRecord] = []

    for origin, destination in corridors:
        conns = fetch_live_train_connections(origin, destination, date_str, time_str)
        direct_conns = [c for c in conns if int(getattr(c, "changes", 0) or 0) == 0][:max_per_route]
        for conn in direct_conns:
            t_num = str(getattr(conn, "train_number", "")).strip()
            dep_t = str(getattr(conn, "departure_time", time_str)).strip()
            if not t_num:
                continue
            try:
                segments = resolve_real_route(origin, destination, t_num, date_str, dep_t)
                if not segments:
                    continue
                avail = await scanner.scan_train(
                    segments=segments,
                    train_number=t_num,
                    travel_date=date_str,
                )
                rec = evaluate_scanned_train(t_num, origin, destination, date_str, dep_t, segments, avail)
            except Exception as exc:
                rec = TrainOccupancyRecord(
                    train_number=t_num,
                    origin=origin,
                    destination=destination,
                    date=date_str,
                    departure_time=dep_t,
                    segments_total=0,
                    total_duration_min=0,
                    full_route_single_seat=False,
                    segmented_100pct_seated=False,
                    best_transfers=None,
                    best_standing_min=0,
                    seated_pct=0.0,
                    error=str(exc),
                )
            records.append(rec)
            if delay_seconds > 0:
                await asyncio.sleep(delay_seconds)
    return records


def build_arg_parser() -> argparse.ArgumentParser:
    default_date = (datetime.now() + timedelta(days=2)).strftime("%Y-%m-%d")
    parser = argparse.ArgumentParser(description="Generate SiadaICie PKP occupancy mini-report.")
    parser.add_argument("--date", default=default_date, help="Travel date YYYY-MM-DD")
    parser.add_argument("--time", default="14:00", help="Start departure time HH:MM")
    parser.add_argument("--max-per-route", type=int, default=3, help="Max direct trains per corridor")
    parser.add_argument("--delay", type=float, default=3.0, help="Polite pause in seconds between train scans")
    parser.add_argument("--out-dir", default="reports", help="Output directory for JSON and Markdown files")
    return parser


def main(argv: Optional[Sequence[str]] = None) -> int:
    args = build_arg_parser().parse_args(argv)
    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    records = asyncio.run(
        run_live_scan(
            corridors=DEFAULT_CORRIDORS,
            date_str=args.date,
            time_str=args.time,
            max_per_route=max(1, args.max_per_route),
            delay_seconds=max(0.0, args.delay),
        )
    )
    summary = summarize_results(records, args.date)
    md = render_markdown_report(summary, records)

    json_path = out_dir / f"occupancy_report_{args.date}.json"
    md_path = out_dir / f"occupancy_report_{args.date}.md"
    json_path.write_text(
        json.dumps(
            {"summary": asdict(summary), "records": [asdict(r) for r in records]},
            ensure_ascii=False,
            indent=2,
        ),
        encoding="utf-8",
    )
    md_path.write_text(md, encoding="utf-8")
    print(f"Saved report: {md_path} ({summary.successful_scans} trains scanned)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
