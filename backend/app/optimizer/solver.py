"""
Seat Optimization Solver (DAG / Dynamic Programming).

Finds optimal seat strategies for a train journey, handling:
- Continuous availability blocks (intervals)
- Overlapping windows with early transfers
- Quadratic carriage distance penalties with profile multipliers
- Standing corridor fallback
- Disconnected EZT unit penalties
- Equivalent-seat pruning for fast DP on large seat matrices
- Top-K diverse strategy generation (preferring distinct carriages when possible)
"""
from typing import Any, List, Dict, Tuple, Optional, Set
from pydantic import BaseModel

from backend.app.models.domain import OptimizationProfile, SeatFilterPrefs
from backend.app.engine.scorer import get_profile_multipliers
from backend.app.scraper.grm_parser import (
    _pkp_compartment_neighbors,
    is_seat_allowed,
    normalize_hhmm,
    seat_priority_tier,
    seat_tier_penalty,
)


class SeatMeta(BaseModel):
    seat_uid: str               # np. "10_12" (Wagon 10, Miejsce 12)
    carriage_no: int            # np. 10
    seat_no: str                # np. "12"
    compartment_no: Optional[int] = None  # Numer przedziału (lub rzędu w bezprzedziałowym)
    seat_tags: List[str] = []


class AvailabilityBlock(BaseModel):
    block_id: str
    seat: SeatMeta
    start_seg: int              # Indeks stacji początkowej bloku (np. 0 dla stacji A)
    end_seg: int                # Indeks stacji końcowej bloku (np. 2 dla stacji C)
    duration_min: int           # Łączny czas jazdy w minutach na tym odcinku
    is_standing: bool = False   # True tylko dla sztucznego węzła ratunkowego (korytarz)


class PathStep(BaseModel):
    seat_uid: str
    carriage_no: int
    seat_no: str
    from_station_idx: int
    to_station_idx: int
    from_station_name: str
    to_station_name: str
    duration_min: int
    departure_time: Optional[str] = None
    arrival_time: Optional[str] = None
    price_pln: Optional[float] = None
    is_standing: bool = False
    transfer_instruction: Optional[str] = None
    compartment: Optional[int] = None
    seat_tags: List[str] = []
    alternative_seats_in_same_carriage: List[str] = []
    adjacent_free_ratio: Optional[float] = None
    compartment_free_ratio: Optional[float] = None
    privacy_label: Optional[str] = None
    passenger_index: int = 1
    group_seats: List[str] = []
    group_seat_uids: List[str] = []
    proximity_label: Optional[str] = None


class OptimizationStrategy(BaseModel):
    rank: int
    title: str
    total_score: float
    transfers_count: int
    total_standing_min: int
    carriages_used: List[int]
    steps: List[PathStep]
    tickets_to_buy: List[str] = []
    purchase_instructions: List[str] = []
    passenger_count: int = 1
    group_mode: str = "TOGETHER"
    group_summary: Optional[str] = None
    passenger_plans: List[Dict[str, Any]] = []


class OptimizerConfig(BaseModel):
    profile: OptimizationProfile = OptimizationProfile.BALANCED
    seat_filters: SeatFilterPrefs = SeatFilterPrefs()
    excluded_carriages: List[int] = []
    excluded_seats: List[str] = []
    w_duration: float = 1000.0
    w_final_bonus: float = 250.0
    p_base_transfer: float = 1000.0  # W_TICKET = 1000.0
    p_standing_per_min: float = 25.0
    w_wars_crossing_penalty: float = 80.0
    w_privacy_compartment: float = 260.0
    w_privacy_adjacent: float = 110.0
    wars_carriage_no: Optional[int] = None
    # Lista par wagonów bez przejścia międzywagonowego (np. podwójny Flirt/Pendolino: [(8, 9)])
    disconnected_carriages: List[Tuple[int, int]] = []


def _add_minutes_hhmm(hhmm: str, delta_min: int) -> Optional[str]:
    norm = normalize_hhmm(hhmm)
    if not norm:
        return None
    hh, mm = int(norm[:2]), int(norm[3:5])
    total = (hh * 60 + mm + int(delta_min)) % 1440
    return f"{total // 60:02d}:{total % 60:02d}"


def _resolve_step_times(
    start_seg: int,
    end_seg: int,
    duration_min: int,
    departure_times: Optional[List[str]] = None,
    arrival_times: Optional[List[str]] = None,
) -> Tuple[Optional[str], Optional[str]]:
    """Resolves (departure_time, arrival_time) in HH:MM format for a step spanning [start_seg, end_seg)."""
    dep_t: Optional[str] = None
    if departure_times and 0 <= start_seg < len(departure_times):
        dep_t = normalize_hhmm(departure_times[start_seg])

    arr_t: Optional[str] = None
    if arrival_times and 0 <= end_seg - 1 < len(arrival_times):
        arr_t = normalize_hhmm(arrival_times[end_seg - 1])
    if arr_t is None and departure_times and 0 <= end_seg < len(departure_times):
        arr_t = normalize_hhmm(departure_times[end_seg])
    if arr_t is None and dep_t is not None:
        arr_t = _add_minutes_hhmm(dep_t, duration_min)
    return dep_t, arr_t


def parse_profile(raw_profile: Optional[str]) -> OptimizationProfile:
    """Safely parse profile name into OptimizationProfile, defaulting to BALANCED."""
    if not raw_profile:
        return OptimizationProfile.BALANCED
    try:
        return OptimizationProfile(raw_profile.strip().upper())
    except ValueError:
        return OptimizationProfile.BALANCED


def format_transfers_pl(count: int) -> str:
    """Formats transfer count with proper Polish pluralization."""
    n = int(count)
    if n <= 0:
        return "bez przesiadek"
    if n == 1:
        return "1 przesiadka"
    if 2 <= (n % 10) <= 4 and not (12 <= (n % 100) <= 14):
        return f"{n} przesiadki"
    return f"{n} przesiadek"


def _merge_consecutive_standing_blocks(path: List[AvailabilityBlock]) -> List[AvailabilityBlock]:
    """Merges adjacent STANDING corridor blocks into a single continuous corridor leg."""
    merged: List[AvailabilityBlock] = []
    for block in path:
        if block.is_standing and merged and merged[-1].is_standing and merged[-1].end_seg == block.start_seg:
            prev = merged[-1]
            merged[-1] = AvailabilityBlock(
                block_id=f"STANDING_{prev.start_seg}_{block.end_seg}",
                seat=prev.seat,
                start_seg=prev.start_seg,
                end_seg=block.end_seg,
                duration_min=prev.duration_min + block.duration_min,
                is_standing=True,
            )
        else:
            merged.append(block)
    return merged


def _build_layout_seat_index(
    wagon_layouts: Optional[Dict[str, Any]],
) -> Dict[int, Dict[str, Any]]:
    """
    Precomputes per-carriage spatial metadata from wagon_layouts:
      c_no -> {
        "seats": {seat_no: {"x": float, "y": float, "compartment": Optional[int], "neighbors": Set[str]}},
        "coords_valid": bool,
        "d_min": float,
      }
    """
    index: Dict[int, Dict[str, Any]] = {}
    if not wagon_layouts:
        return index

    for c_key, lay in wagon_layouts.items():
        if not isinstance(lay, dict):
            continue
        try:
            c_no = int(lay.get("carriage_no") if lay.get("carriage_no") is not None else c_key)
        except (TypeError, ValueError):
            continue

        seats_dict: Dict[str, Dict[str, Any]] = {}
        coord_points: List[Tuple[float, float]] = []
        for s_entry in (lay.get("seats") or []):
            if not isinstance(s_entry, dict):
                continue
            s_no = str(s_entry.get("seat_no") or "").strip()
            if not s_no:
                continue
            try:
                x_val = float(s_entry.get("x") or 0.0)
                y_val = float(s_entry.get("y") or 0.0)
            except (TypeError, ValueError):
                x_val, y_val = 0.0, 0.0
            comp_raw = s_entry.get("compartment")
            try:
                comp_val = int(comp_raw) if comp_raw is not None else None
            except (TypeError, ValueError):
                comp_val = None
            nbrs = {str(n).strip() for n in (s_entry.get("neighbors") or []) if str(n).strip()}
            seats_dict[s_no] = {
                "x": x_val,
                "y": y_val,
                "compartment": comp_val,
                "neighbors": nbrs,
            }
            coord_points.append((x_val, y_val))

        coords_valid = len(coord_points) >= 2 and any(
            abs(px - coord_points[0][0]) > 1e-3 or abs(py - coord_points[0][1]) > 1e-3
            for px, py in coord_points[1:]
        )

        d_min = 32.0
        if coords_valid:
            nn_dists: List[float] = []
            for i, (ax, ay) in enumerate(coord_points):
                best = float("inf")
                for j, (bx, by) in enumerate(coord_points):
                    if i == j:
                        continue
                    d = ((ax - bx) ** 2 + (ay - by) ** 2) ** 0.5
                    if d > 1e-3 and d < best:
                        best = d
                if best < float("inf"):
                    nn_dists.append(best)
            if nn_dists:
                nn_dists.sort()
                d_min = nn_dists[len(nn_dists) // 2]

        index[c_no] = {
            "seats": seats_dict,
            "coords_valid": coords_valid,
            "d_min": d_min,
        }

    return index


def _is_direct_pkp_neighbor_pair(
    seat_a: SeatMeta,
    seat_b: SeatMeta,
    comp_a: Optional[int],
    comp_b: Optional[int],
) -> bool:
    """Exact Tier-1 PKP compartment fallback neighbor check shared by penalty & DP precomputation."""
    if comp_a is None or comp_a != comp_b:
        return False
    s_a_str = str(seat_a.seat_no)
    s_b_str = str(seat_b.seat_no)
    int_a = int(s_a_str) if s_a_str.isdigit() else None
    if comp_a >= 1 and int_a is not None and int_a >= 10:
        base = comp_a * 10
        full_slots = sorted({str(base + u) for u in (1, 2, 3, 4, 5, 6)} | {s_a_str, s_b_str})
    else:
        full_slots = sorted({s_a_str, s_b_str})
    return (
        s_b_str in _pkp_compartment_neighbors(s_a_str, full_slots)
        or s_a_str in _pkp_compartment_neighbors(s_b_str, full_slots)
    )


def calculate_transfer_penalty(
    seat_a: SeatMeta,
    seat_b: SeatMeta,
    is_standing_b: bool,
    config: OptimizerConfig,
    wagon_layouts: Optional[Dict[str, Any]] = None,
    carriage_order: Optional[List[int]] = None,
    _layout_index: Optional[Dict[int, Dict[str, Any]]] = None,
) -> float:
    """
    Oblicza koszt fizycznej przesiadki z miejsca A na miejsce B z uwzględnieniem profilu,
    fizycznej kolejności wagonów (carriage_order) oraz geometrii miejsc (wagon_layouts).
    Baza: W_TICKET = 1000.0 * base_transfer_multiplier za każdą przesiadkę.
    """
    dist_mult, transfer_mult = get_profile_multipliers(config.profile)
    base_transfer = config.p_base_transfer * transfer_mult

    if seat_a.seat_uid == "STANDING" and (is_standing_b or seat_b.seat_uid == "STANDING"):
        return 0.0

    if is_standing_b or seat_a.seat_uid == "STANDING" or seat_b.seat_uid == "STANDING":
        return base_transfer + 100.0

    if seat_a.seat_uid == seat_b.seat_uid:
        return 0.0

    c_a, c_b = seat_a.carriage_no, seat_b.carriage_no
    use_order = bool(carriage_order and c_a in carriage_order and c_b in carriage_order)
    if use_order:
        idx_a = carriage_order.index(c_a)  # type: ignore[union-attr]
        idx_b = carriage_order.index(c_b)  # type: ignore[union-attr]
        delta_c = abs(idx_a - idx_b)
    else:
        idx_a = None
        idx_b = None
        delta_c = abs(c_a - c_b)

    # Sprawdź, czy między wagonem A i B nie ma fizycznej blokady przejścia (np. 2 złączone jednostki EZT)
    for disc_1, disc_2 in config.disconnected_carriages:
        if use_order and disc_1 in carriage_order and disc_2 in carriage_order:  # type: ignore[operator]
            i1 = carriage_order.index(disc_1)  # type: ignore[union-attr]
            i2 = carriage_order.index(disc_2)  # type: ignore[union-attr]
            low_i, high_i = min(i1, i2), max(i1, i2)
            if min(idx_a, idx_b) <= low_i and max(idx_a, idx_b) >= high_i:  # type: ignore[type-var]
                return base_transfer + 600.0 * dist_mult
        else:
            low, high = min(disc_1, disc_2), max(disc_1, disc_2)
            if min(c_a, c_b) <= low and max(c_a, c_b) >= high:
                return base_transfer + 600.0 * dist_mult

    int_a = int(seat_a.seat_no) if seat_a.seat_no.isdigit() else None
    int_b = int(seat_b.seat_no) if seat_b.seat_no.isdigit() else None
    seat_diff = abs(int_a - int_b) if (int_a is not None and int_b is not None) else 10

    # Przypadek 1: Ten sam wagon (4-tier proximity penalty, zawsze <= 65.0 < 100.0)
    if delta_c == 0:
        l_idx = _layout_index
        if l_idx is None and wagon_layouts:
            sub_lay = wagon_layouts.get(str(c_a))
            l_idx = _build_layout_seat_index({str(c_a): sub_lay}) if sub_lay else {}
        car_idx = l_idx.get(c_a) if l_idx else None
        car_seats = car_idx["seats"] if car_idx else {}
        s_a_str = str(seat_a.seat_no)
        s_b_str = str(seat_b.seat_no)
        entry_a = car_seats.get(s_a_str)
        entry_b = car_seats.get(s_b_str)

        comp_a = (
            entry_a["compartment"]
            if (entry_a and entry_a["compartment"] is not None)
            else (
                seat_a.compartment_no
                if seat_a.compartment_no is not None
                else (int_a // 10 if int_a is not None and int_a >= 10 else (1 if int_a is not None else None))
            )
        )
        comp_b = (
            entry_b["compartment"]
            if (entry_b and entry_b["compartment"] is not None)
            else (
                seat_b.compartment_no
                if seat_b.compartment_no is not None
                else (int_b // 10 if int_b is not None and int_b >= 10 else (1 if int_b is not None else None))
            )
        )

        # Tier 1: Direct geometric or PKP compartment neighbor
        is_direct_nbr = False
        if entry_a is not None or entry_b is not None:
            is_direct_nbr = (
                (entry_a is not None and s_b_str in entry_a["neighbors"])
                or (entry_b is not None and s_a_str in entry_b["neighbors"])
            )
        if not is_direct_nbr and entry_a is None and entry_b is None:
            is_direct_nbr = _is_direct_pkp_neighbor_pair(seat_a, seat_b, comp_a, comp_b)

        if is_direct_nbr:
            dist_penalty = 4.0 + 0.05 * min(20, seat_diff)
            return base_transfer + dist_penalty * dist_mult

        # Tier 2: Same compartment or immediate row/cluster (12.0 .. 24.0)
        norm_dist: Optional[float] = None
        if (
            car_idx is not None
            and car_idx["coords_valid"]
            and car_idx["d_min"] > 1e-3
            and entry_a is not None
            and entry_b is not None
        ):
            euclid = ((entry_a["x"] - entry_b["x"]) ** 2 + (entry_a["y"] - entry_b["y"]) ** 2) ** 0.5
            norm_dist = euclid / car_idx["d_min"]

        same_comp = comp_a is not None and comp_b is not None and comp_a == comp_b
        if (norm_dist is not None and norm_dist <= 2.6) or same_comp:
            proximity_metric = (norm_dist * 3.5) if norm_dist is not None else float(seat_diff)
            dist_penalty = 12.0 + min(12.0, proximity_metric)
            return base_transfer + dist_penalty * dist_mult

        # Tier 3: Same carriage, different compartment (40.0 .. 65.0, strictly < 100.0)
        if comp_a is not None and comp_b is not None:
            comp_delta = float(abs(comp_a - comp_b))
        else:
            comp_delta = seat_diff / 10.0
        dist_penalty = 40.0 + min(25.0, comp_delta * 5.0)
        return base_transfer + dist_penalty * dist_mult

    # Przypadek 2: Zmiana wagonu (nieliniowa kara kwadratowa 100 * delta^2)
    dist_penalty = 100.0 * (delta_c ** 2)

    # Dodatkowa kara za przechodzenie przez wagon gastronomiczny WARS
    if config.wars_carriage_no is not None:
        w_no = config.wars_carriage_no
        if use_order and w_no in carriage_order:  # type: ignore[operator]
            idx_w = carriage_order.index(w_no)  # type: ignore[union-attr]
            if min(idx_a, idx_b) < idx_w < max(idx_a, idx_b):  # type: ignore[type-var]
                dist_penalty += config.w_wars_crossing_penalty
        elif min(c_a, c_b) < w_no < max(c_a, c_b):
            dist_penalty += config.w_wars_crossing_penalty

    dist_penalty += 0.01 * min(100, seat_diff)
    return base_transfer + dist_penalty * dist_mult


def _build_privacy_context(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    wagon_layouts: Optional[Dict[str, Any]],
    num_segments: int,
) -> Dict[str, Dict[str, Any]]:
    """
    Precomputes per-seat, per-segment privacy flags:
      - adj_free: List[bool] (length num_segments): True when seat has known neighbors and ALL neighbors are free
      - comp_free: List[bool] (length num_segments): True when seat is in a compartment with >= 2 seats and ALL seats in that compartment are free
    """
    layouts = wagon_layouts or {}
    # Index layout metadata per carriage
    layout_neighbors: Dict[str, List[str]] = {}
    layout_comp_members: Dict[Tuple[int, int], List[str]] = {}
    layout_type_by_carriage: Dict[int, str] = {}

    for c_key, lay in layouts.items():
        if not isinstance(lay, dict):
            continue
        try:
            c_no = int(lay.get("carriage_no") if lay.get("carriage_no") is not None else c_key)
        except (TypeError, ValueError):
            continue
        layout_type_by_carriage[c_no] = str(lay.get("layout_type") or "compartment")
        for s_entry in lay.get("seats") or []:
            if not isinstance(s_entry, dict):
                continue
            s_no = str(s_entry.get("seat_no") or "").strip()
            if not s_no:
                continue
            uid = f"{c_no}_{s_no}"
            nbrs = [f"{c_no}_{n}" for n in (s_entry.get("neighbors") or []) if str(n).strip()]
            layout_neighbors[uid] = nbrs
            comp = s_entry.get("compartment")
            if comp is not None:
                layout_comp_members.setdefault((c_no, int(comp)), []).append(uid)

    # Also build fallback compartment membership for carriages without SVG layout
    fallback_comp_seat_nos: Dict[Tuple[int, int], List[str]] = {}
    for uid, meta in seats_meta.items():
        comp = meta.compartment_no
        if comp is None and meta.seat_no.isdigit():
            n = int(meta.seat_no)
            comp = n // 10 if n >= 10 else 1
        if comp is not None:
            fallback_comp_seat_nos.setdefault((meta.carriage_no, comp), []).append(meta.seat_no)

    ctx: Dict[str, Dict[str, Any]] = {}
    for uid in availability_matrix:
        meta = seats_meta.get(uid)
        if meta is None:
            continue
        c_no = meta.carriage_no
        comp = meta.compartment_no
        if comp is None and meta.seat_no.isdigit():
            n = int(meta.seat_no)
            comp = n // 10 if n >= 10 else 1

        # Resolve neighbor UIDs
        if uid in layout_neighbors:
            nbr_uids = layout_neighbors[uid]
        elif comp is not None:
            comp_nos = fallback_comp_seat_nos.get((c_no, comp), [])
            # Include standard 6-seat compartment slots so missing (occupied) neighbors are treated as occupied
            if comp >= 1 and meta.seat_no.isdigit() and int(meta.seat_no) >= 10:
                base = comp * 10
                full_slots = sorted(set(comp_nos) | {str(base + u) for u in (1, 2, 3, 4, 5, 6)})
            else:
                full_slots = comp_nos
            nbr_uids = [f"{c_no}_{n}" for n in _pkp_compartment_neighbors(meta.seat_no, full_slots)]
        else:
            nbr_uids = []

        # Resolve compartment member UIDs (only for compartment carriages)
        l_type = layout_type_by_carriage.get(c_no, "compartment")
        comp_uids: List[str] = []
        if l_type == "compartment" and comp is not None:
            if (c_no, comp) in layout_comp_members:
                comp_uids = layout_comp_members[(c_no, comp)]
            elif comp >= 1 and meta.seat_no.isdigit() and int(meta.seat_no) >= 10:
                base = comp * 10
                comp_uids = [f"{c_no}_{base + u}" for u in (1, 2, 3, 4, 5, 6)]

        adj_free: List[bool] = []
        comp_free: List[bool] = []
        for s_idx in range(num_segments):
            if nbr_uids:
                is_adj = all(
                    (s_idx < len(availability_matrix.get(n_uid, [])) and availability_matrix[n_uid][s_idx] == 1)
                    for n_uid in nbr_uids
                )
            else:
                is_adj = False
            adj_free.append(is_adj)

            if len(comp_uids) >= 2:
                is_comp = all(
                    (s_idx < len(availability_matrix.get(c_uid, [])) and availability_matrix[c_uid][s_idx] == 1)
                    for c_uid in comp_uids
                )
            else:
                is_comp = False
            comp_free.append(is_comp)

        ctx[uid] = {
            "adj_free": adj_free,
            "comp_free": comp_free,
            "neighbor_uids": nbr_uids,
            "comp_uids": comp_uids,
        }

    return ctx


def _compute_block_privacy_metrics(
    block: AvailabilityBlock,
    segment_durations: List[int],
    privacy_ctx: Optional[Dict[str, Dict[str, Any]]],
) -> Tuple[Optional[float], Optional[float], Optional[str]]:
    """
    Returns (adjacent_free_ratio, compartment_free_ratio, privacy_label) for a seated block.
    """
    if block.is_standing or not privacy_ctx:
        return None, None, None
    entry = privacy_ctx.get(block.seat.seat_uid)
    if not entry:
        return None, None, None

    adj_flags: List[bool] = entry["adj_free"]
    comp_flags: List[bool] = entry["comp_free"]
    total_dur = 0
    adj_dur = 0
    comp_dur = 0
    seg_count = 0
    adj_segs = 0
    comp_segs = 0

    for k in range(block.start_seg, block.end_seg):
        if k >= len(segment_durations):
            break
        d = max(1, int(segment_durations[k]))
        total_dur += d
        seg_count += 1
        if k < len(adj_flags) and adj_flags[k]:
            adj_dur += d
            adj_segs += 1
        if k < len(comp_flags) and comp_flags[k]:
            comp_dur += d
            comp_segs += 1

    if total_dur <= 0 or seg_count <= 0:
        return None, None, None

    adj_ratio = round(adj_dur / total_dur, 3) if entry["neighbor_uids"] else None
    comp_ratio = round(comp_dur / total_dur, 3) if len(entry["comp_uids"]) >= 2 else None

    label: Optional[str] = None
    if comp_ratio is not None and comp_segs == seg_count:
        label = "Pusty przedział"
    elif comp_ratio is not None and comp_segs > 0:
        label = f"Pusty przedział na {comp_segs}/{seg_count} odc."
    elif adj_ratio is not None and adj_segs == seg_count:
        label = "Wolne miejsce obok"
    elif adj_ratio is not None and adj_segs > 0:
        label = f"Pusto obok na {adj_segs}/{seg_count} odc."

    return adj_ratio, comp_ratio, label


def _prune_equivalent_seats(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    excluded_seats: Set[str],
    excluded_carriages: Set[int],
    seat_filters: Optional[SeatFilterPrefs] = None,
    privacy_ctx: Optional[Dict[str, Dict[str, Any]]] = None,
    preserve_privacy_distinct: bool = False,
    wagon_layouts: Optional[Dict[str, Any]] = None,
) -> Dict[str, List[int]]:
    """
    Deduplicates seats sharing the exact same (carriage_no, compartment_no, tier, availability_vector).
    Keeps lowest and highest seat numbers as standard representatives per equivalence class,
    PLUS any handoff-boundary seats whose direct neighbor has a differing availability vector
    (non-zero on at least one segment where the seat itself is 0), capped at 6 seats per class.
    """
    # Build direct neighbor map across candidate seats (layout neighbors first, then PKP compartment fallback)
    layout_nbrs: Dict[str, Set[str]] = {}
    if wagon_layouts:
        for c_key, lay in wagon_layouts.items():
            if not isinstance(lay, dict):
                continue
            try:
                c_no = int(lay.get("carriage_no") if lay.get("carriage_no") is not None else c_key)
            except (TypeError, ValueError):
                continue
            for s_entry in (lay.get("seats") or []):
                if not isinstance(s_entry, dict):
                    continue
                s_no = str(s_entry.get("seat_no") or "").strip()
                if not s_no:
                    continue
                uid = f"{c_no}_{s_no}"
                for n_no in (s_entry.get("neighbors") or []):
                    n_str = str(n_no).strip()
                    if n_str:
                        n_uid = f"{c_no}_{n_str}"
                        layout_nbrs.setdefault(uid, set()).add(n_uid)
                        layout_nbrs.setdefault(n_uid, set()).add(uid)

    comp_seat_nos: Dict[Tuple[int, int], List[str]] = {}
    for uid in availability_matrix:
        meta = seats_meta.get(uid)
        if meta is None:
            continue
        comp = meta.compartment_no
        if comp is None and meta.seat_no.isdigit():
            n = int(meta.seat_no)
            comp = n // 10 if n >= 10 else 1
        if comp is not None:
            comp_seat_nos.setdefault((meta.carriage_no, comp), []).append(meta.seat_no)

    # Precompute bidirectional fallback PKP compartment neighbors for seats not covered by wagon_layouts
    fallback_nbrs: Dict[str, Set[str]] = {}
    for uid, meta in seats_meta.items():
        if uid not in availability_matrix or uid in layout_nbrs:
            continue
        comp = meta.compartment_no
        if comp is None and meta.seat_no.isdigit():
            n = int(meta.seat_no)
            comp = n // 10 if n >= 10 else 1
        if comp is not None:
            comp_nos = comp_seat_nos.get((meta.carriage_no, comp), [])
            for n_no in _pkp_compartment_neighbors(meta.seat_no, comp_nos):
                n_uid = f"{meta.carriage_no}_{n_no}"
                fallback_nbrs.setdefault(uid, set()).add(n_uid)
                fallback_nbrs.setdefault(n_uid, set()).add(uid)

    # Identify handoff-boundary seats before grouping
    boundary_seats: Set[str] = set()
    for seat_uid, vec_u in availability_matrix.items():
        if seat_uid in excluded_seats:
            continue
        meta = seats_meta.get(seat_uid)
        if meta is None or meta.carriage_no in excluded_carriages:
            continue
        if not is_seat_allowed(meta.seat_tags, seat_filters):
            continue

        if seat_uid in layout_nbrs:
            nbr_uids = layout_nbrs[seat_uid]
        else:
            nbr_uids = fallback_nbrs.get(seat_uid, set())

        for n_uid in nbr_uids:
            if n_uid in excluded_seats or n_uid not in availability_matrix:
                continue
            vec_v = availability_matrix[n_uid]
            if vec_v != vec_u and any(
                vec_u[k] == 0 and vec_v[k] == 1 for k in range(min(len(vec_u), len(vec_v)))
            ):
                boundary_seats.add(seat_uid)
                break

    groups: Dict[Tuple[Any, ...], List[str]] = {}
    for seat_uid, vec in availability_matrix.items():
        if seat_uid in excluded_seats:
            continue
        meta = seats_meta[seat_uid]
        if meta.carriage_no in excluded_carriages:
            continue
        if not is_seat_allowed(meta.seat_tags, seat_filters):
            continue
        tier = seat_priority_tier(meta.seat_tags)
        if preserve_privacy_distinct and privacy_ctx and seat_uid in privacy_ctx:
            p_entry = privacy_ctx[seat_uid]
            key: Tuple[Any, ...] = (
                meta.carriage_no,
                meta.compartment_no,
                tier,
                tuple(vec),
                tuple(p_entry["adj_free"]),
                tuple(p_entry["comp_free"]),
            )
        else:
            key = (meta.carriage_no, meta.compartment_no, tier, tuple(vec))
        groups.setdefault(key, []).append(seat_uid)

    pruned: Dict[str, List[int]] = {}
    for uid_list in groups.values():
        uid_list.sort(
            key=lambda u: (
                int(seats_meta[u].seat_no) if seats_meta[u].seat_no.isdigit() else 999,
                seats_meta[u].seat_no,
            )
        )
        kept: List[str] = [uid_list[0]]
        if len(uid_list) > 1:
            kept.append(uid_list[-1])
        for u in uid_list:
            if u in boundary_seats and u not in kept:
                kept.append(u)
            if len(kept) >= 6:
                break
        for u in kept:
            pruned[u] = availability_matrix[u]

    return pruned


def generate_candidate_blocks(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    segment_durations: List[int],
) -> List[AvailabilityBlock]:
    """
    Generuje wszystkie pod-przedziały [s_start, s_end) dla każdego miejsca, które jest ciągle wolne.
    Dzięki wygenerowaniu wszystkich pod-przedziałów (a nie tylko maksymalnych),
    algorytm w naturalny sposób obsługuje przesiadki na zakładkę.
    """
    num_segments = len(segment_durations)
    blocks: List[AvailabilityBlock] = []

    for seat_uid, seg_vector in availability_matrix.items():
        meta = seats_meta[seat_uid]
        for i in range(num_segments):
            if seg_vector[i] != 1:
                continue
            current_dur = 0
            for j in range(i + 1, num_segments + 1):
                if seg_vector[j - 1] != 1:
                    break
                current_dur += segment_durations[j - 1]
                blocks.append(
                    AvailabilityBlock(
                        block_id=f"{seat_uid}_{i}_{j}",
                        seat=meta,
                        start_seg=i,
                        end_seg=j,
                        duration_min=current_dur,
                        is_standing=False,
                    )
                )

    # Dodaj awaryjne bloki "STANDING_CORRIDOR" na pojedyncze odcinki
    standing_meta = SeatMeta(seat_uid="STANDING", carriage_no=0, seat_no="KORYTARZ")
    for i in range(num_segments):
        blocks.append(
            AvailabilityBlock(
                block_id=f"STANDING_{i}_{i+1}",
                seat=standing_meta,
                start_seg=i,
                end_seg=i + 1,
                duration_min=segment_durations[i],
                is_standing=True,
            )
        )

    return blocks


def score_single_block(
    block: AvailabilityBlock,
    total_trip_min: int,
    num_segments: int,
    config: OptimizerConfig,
    segment_durations: Optional[List[int]] = None,
    privacy_ctx: Optional[Dict[str, Dict[str, Any]]] = None,
) -> float:
    """Oblicza punkty użyteczności za pojedynczy blok ciągłego siedzenia."""
    if block.is_standing:
        _, transfer_mult = get_profile_multipliers(config.profile)
        return -config.p_standing_per_min * block.duration_min * transfer_mult

    # Nieliniowa premia za długi nieprzerwany czas siedzenia (wykładnik 1.6)
    ratio = block.duration_min / max(1.0, float(total_trip_min))
    score = config.w_duration * (ratio ** 1.6)

    # Bonus za dojechanie na tym miejscu do samego końca trasy
    if block.end_seg == num_segments:
        score += config.w_final_bonus * ratio

    if config.profile == OptimizationProfile.MAX_PRIVACY and privacy_ctx and segment_durations:
        adj_ratio, comp_ratio, _ = _compute_block_privacy_metrics(block, segment_durations, privacy_ctx)
        raw_privacy_bonus = 0.0
        if comp_ratio is not None and comp_ratio > 0.0:
            raw_privacy_bonus += config.w_privacy_compartment * ratio * comp_ratio
        if adj_ratio is not None and adj_ratio > 0.0:
            raw_privacy_bonus += config.w_privacy_adjacent * ratio * adj_ratio
        # Cap privacy bonus on partial legs below the same-carriage-vs-carriage-jump margin (100 - 65 = 35)
        if block.duration_min < total_trip_min:
            score += min(25.0, raw_privacy_bonus)
        else:
            score += raw_privacy_bonus

    score -= seat_tier_penalty(block.seat.seat_tags)
    return score


def _build_direct_neighbor_uids(
    seats_by_car: Dict[int, List[SeatMeta]],
    layout_index: Optional[Dict[int, Dict[str, Any]]],
) -> Tuple[Dict[str, Set[str]], Set[int]]:
    """
    Builds exact direct-neighbor UID sets per carriage matching Tier 1 in calculate_transfer_penalty,
    plus a set of carriages whose fallback compartment exceeds 16 seats (so Step 2 uses the universal
    Tier-1 lower bound 4.0 * dist_mult instead of 12.0 * dist_mult, guaranteeing 100% exactness).
    """
    direct_nbrs: Dict[str, Set[str]] = {}
    tier1_bounded_cars: Set[int] = set()
    for c_no, car_metas in seats_by_car.items():
        uids_by_seat_no: Dict[str, List[str]] = {}
        for m in car_metas:
            uids_by_seat_no.setdefault(str(m.seat_no), []).append(m.seat_uid)

        car_idx = layout_index.get(c_no) if layout_index else None
        car_seats = car_idx["seats"] if car_idx else {}

        missing_by_comp: Dict[int, List[SeatMeta]] = {}
        for m in car_metas:
            s_str = str(m.seat_no)
            entry = car_seats.get(s_str)
            if entry is not None:
                for n_no in entry["neighbors"]:
                    for n_uid in uids_by_seat_no.get(n_no, ()):
                        if n_uid != m.seat_uid:
                            direct_nbrs.setdefault(m.seat_uid, set()).add(n_uid)
                            direct_nbrs.setdefault(n_uid, set()).add(m.seat_uid)
            else:
                int_s = int(s_str) if s_str.isdigit() else None
                comp = (
                    m.compartment_no
                    if m.compartment_no is not None
                    else (int_s // 10 if int_s is not None and int_s >= 10 else (1 if int_s is not None else None))
                )
                if comp is not None:
                    missing_by_comp.setdefault(comp, []).append(m)

        # Exact pairwise PKP compartment fallback for pairs where neither seat is in wagon_layouts
        for comp, comp_metas in missing_by_comp.items():
            cnt = len(comp_metas)
            if cnt < 2:
                continue
            if cnt > 16:
                tier1_bounded_cars.add(c_no)
                continue
            for idx_i in range(cnt):
                m_i = comp_metas[idx_i]
                for idx_j in range(idx_i + 1, cnt):
                    m_j = comp_metas[idx_j]
                    if m_i.seat_uid == m_j.seat_uid:
                        continue
                    if _is_direct_pkp_neighbor_pair(m_i, m_j, comp, comp):
                        direct_nbrs.setdefault(m_i.seat_uid, set()).add(m_j.seat_uid)
                    if _is_direct_pkp_neighbor_pair(m_j, m_i, comp, comp):
                        direct_nbrs.setdefault(m_j.seat_uid, set()).add(m_i.seat_uid)

    return direct_nbrs, tier1_bounded_cars


def _run_factored_dag_dp(
    active_blocks: List[AvailabilityBlock],
    num_segments: int,
    score_fn: Any,
    config: OptimizerConfig,
    require_at_least_one_seat: bool = False,
    wagon_layouts: Optional[Dict[str, Any]] = None,
    carriage_order: Optional[List[int]] = None,
    layout_index: Optional[Dict[int, Dict[str, Any]]] = None,
) -> Optional[Tuple[float, List[AvailabilityBlock]]]:
    """
    Exact O(S * N^2 + N * S * pruned_S) factored DAG DP mathematically equivalent to the
    naive O(S^2 * N^3) block-to-block DP.

    Exploits two exact properties of the recurrence:
      1. Transfer penalty depends only on (seat_u, seat_v), never on start_seg of block u or end_seg of block v.
         Therefore, at every boundary segment e, each next seat v is represented solely by its best block
         starting at e (best_from[e][v]), and all blocks of seat u ending at e share one optimal continuation
         (best_cont[e][u]).
      2. Grouping best_from[e] by carriage sorted by descending DP value and checking Tier-1 direct neighbors
         first enables exact branch-and-bound pruning using Tier-2 (12.0 * dist_mult) and cross-carriage
         (100 * delta_c^2 * dist_mult) lower bounds.
    """
    if num_segments <= 0 or not active_blocks:
        return None

    dist_mult, transfer_mult = get_profile_multipliers(config.profile)
    base_transfer = config.p_base_transfer * transfer_mult
    stand_seat_pen = (
        config.p_base_transfer * transfer_mult * 0.35 + 100.0
        if require_at_least_one_seat
        else base_transfer + 100.0
    )
    same_car_non_nbr_min_pen = base_transfer + 12.0 * dist_mult
    same_car_tier1_min_pen = base_transfer + 4.0 * dist_mult

    l_idx = layout_index if layout_index is not None else (_build_layout_seat_index(wagon_layouts) if wagon_layouts else None)

    car_pos: Dict[int, int] = {}
    if carriage_order:
        for idx_c, c_val in enumerate(carriage_order):
            if c_val not in car_pos:
                car_pos[c_val] = idx_c

    cross_car_lb_cache: Dict[Tuple[int, int], float] = {}

    def _cross_car_min_pen(c_a: int, c_b: int) -> float:
        key = (c_a, c_b)
        cached = cross_car_lb_cache.get(key)
        if cached is not None:
            return cached
        use_order = bool(car_pos and c_a in car_pos and c_b in car_pos)
        if use_order:
            idx_a = car_pos[c_a]
            idx_b = car_pos[c_b]
            delta_c = abs(idx_a - idx_b)
        else:
            idx_a = -1
            idx_b = -1
            delta_c = abs(c_a - c_b)

        for disc_1, disc_2 in config.disconnected_carriages:
            if use_order and disc_1 in car_pos and disc_2 in car_pos:
                i1, i2 = car_pos[disc_1], car_pos[disc_2]
                if min(idx_a, idx_b) <= min(i1, i2) and max(idx_a, idx_b) >= max(i1, i2):
                    val = base_transfer + 600.0 * dist_mult
                    cross_car_lb_cache[key] = val
                    return val
            else:
                if min(c_a, c_b) <= min(disc_1, disc_2) and max(c_a, c_b) >= max(disc_1, disc_2):
                    val = base_transfer + 600.0 * dist_mult
                    cross_car_lb_cache[key] = val
                    return val

        dist_pen = 100.0 * (delta_c ** 2)
        if config.wars_carriage_no is not None:
            w_no = config.wars_carriage_no
            if use_order and w_no in car_pos:
                idx_w = car_pos[w_no]
                if min(idx_a, idx_b) < idx_w < max(idx_a, idx_b):
                    dist_pen += config.w_wars_crossing_penalty
            elif min(c_a, c_b) < w_no < max(c_a, c_b):
                dist_pen += config.w_wars_crossing_penalty

        val = base_transfer + dist_pen * dist_mult
        cross_car_lb_cache[key] = val
        return val

    blocks_by_start: List[List[AvailabilityBlock]] = [[] for _ in range(num_segments)]
    block_map: Dict[str, AvailabilityBlock] = {}
    unique_seats_by_car: Dict[int, Dict[str, SeatMeta]] = {}
    for b in active_blocks:
        if 0 <= b.start_seg < num_segments:
            blocks_by_start[b.start_seg].append(b)
            block_map[b.block_id] = b
            if not b.is_standing:
                unique_seats_by_car.setdefault(b.seat.carriage_no, {})[b.seat.seat_uid] = b.seat

    seats_by_car = {c: list(m_dict.values()) for c, m_dict in unique_seats_by_car.items()}
    direct_nbrs, tier1_bounded_cars = _build_direct_neighbor_uids(seats_by_car, l_idx)

    dp: Dict[str, Tuple[float, Optional[str]]] = {}
    dp_seated: Dict[str, Tuple[float, Optional[str]]] = {}

    # Per boundary segment e (1..num_segments-1):
    # - best_standing_dp[e]: (val, block_id) for best standing block starting at e in dp
    # - best_standing_dp_seated[e]: (val, block_id) for best standing block starting at e in dp_seated
    # - best_global_seated[e]: (val, block_id) for best seated block starting at e in dp
    # - best_from_by_uid[e]: {seat_uid: (val, block_id, seat_meta)}
    # - car_groups[e]: List[(carriage_no, max_val, List[(val, block_id, seat_meta)])]
    # - car_groups_map[e]: {carriage_no: (max_val, List[(val, block_id, seat_meta)])}
    best_standing_dp: List[Optional[Tuple[float, str]]] = [None] * (num_segments + 1)
    best_standing_dp_seated: List[Optional[Tuple[float, str]]] = [None] * (num_segments + 1)
    best_global_seated: List[Optional[Tuple[float, str]]] = [None] * (num_segments + 1)
    best_from_by_uid: List[Dict[str, Tuple[float, str, SeatMeta]]] = [{} for _ in range(num_segments + 1)]
    car_groups: List[List[Tuple[int, float, List[Tuple[float, str, SeatMeta]]]]] = [[] for _ in range(num_segments + 1)]
    car_groups_map: List[Dict[int, Tuple[float, List[Tuple[float, str, SeatMeta]]]]] = [{} for _ in range(num_segments + 1)]
    best_cont_cache: List[Dict[str, Optional[Tuple[float, str]]]] = [{} for _ in range(num_segments + 1)]

    def _get_seated_continuation(end_seg: int, seat_u: SeatMeta) -> Optional[Tuple[float, str]]:
        cache_e = best_cont_cache[end_seg]
        uid_u = seat_u.seat_uid
        if uid_u in cache_e:
            return cache_e[uid_u]

        best_val = float("-inf")
        best_id: Optional[str] = None

        st_entry = best_standing_dp[end_seg]
        if st_entry is not None:
            cand = st_entry[0] - stand_seat_pen
            if cand > best_val:
                best_val = cand
                best_id = st_entry[1]

        c_u = seat_u.carriage_no
        by_uid_e = best_from_by_uid[end_seg]

        # 1. Evaluate Tier-1 direct neighbors in same carriage first to tighten bound immediately
        nbr_set = direct_nbrs.get(uid_u)
        if nbr_set:
            for n_uid in nbr_set:
                n_entry = by_uid_e.get(n_uid)
                if n_entry is None:
                    continue
                pen = calculate_transfer_penalty(
                    seat_u,
                    n_entry[2],
                    False,
                    config,
                    wagon_layouts=wagon_layouts,
                    carriage_order=carriage_order,
                    _layout_index=l_idx,
                )
                cand = n_entry[0] - pen
                if cand > best_val:
                    best_val = cand
                    best_id = n_entry[1]

        # 2. Evaluate remaining seats in same carriage using exact lower bound (Tier-2 12.0, or Tier-1 4.0 for large fallback comps)
        same_car_grp = car_groups_map[end_seg].get(c_u)
        if same_car_grp is not None:
            same_max, same_entries = same_car_grp
            same_car_lb = same_car_tier1_min_pen if c_u in tier1_bounded_cars else same_car_non_nbr_min_pen
            if best_id is None or (same_max - same_car_lb) >= best_val - 1e-9:
                for e_val, e_bid, e_seat in same_entries:
                    if best_id is not None and (e_val - same_car_lb) < best_val - 1e-9:
                        break
                    if e_seat.seat_uid == uid_u or (nbr_set and e_seat.seat_uid in nbr_set):
                        continue
                    pen = calculate_transfer_penalty(
                        seat_u,
                        e_seat,
                        False,
                        config,
                        wagon_layouts=wagon_layouts,
                        carriage_order=carriage_order,
                        _layout_index=l_idx,
                    )
                    cand = e_val - pen
                    if cand > best_val:
                        best_val = cand
                        best_id = e_bid

        # 3. Evaluate other carriages with exact carriage-to-carriage lower bound
        for c_other, grp_max, grp_entries in car_groups[end_seg]:
            if c_other == c_u:
                continue
            min_pen = _cross_car_min_pen(c_u, c_other)
            if best_id is not None and (grp_max - min_pen) < best_val - 1e-9:
                continue
            for e_val, e_bid, e_seat in grp_entries:
                if best_id is not None and (e_val - min_pen) < best_val - 1e-9:
                    break
                pen = calculate_transfer_penalty(
                    seat_u,
                    e_seat,
                    False,
                    config,
                    wagon_layouts=wagon_layouts,
                    carriage_order=carriage_order,
                    _layout_index=l_idx,
                )
                cand = e_val - pen
                if cand > best_val:
                    best_val = cand
                    best_id = e_bid

        res_cont = (best_val, best_id) if best_id is not None else None
        cache_e[uid_u] = res_cont
        return res_cont

    for s_idx in range(num_segments - 1, -1, -1):
        for b in blocks_by_start[s_idx]:
            b_score = score_fn(b)
            if b.end_seg == num_segments:
                dp[b.block_id] = (b_score, None)
                if require_at_least_one_seat and not b.is_standing:
                    dp_seated[b.block_id] = (b_score, None)
                continue

            e_seg = b.end_seg
            if b.is_standing:
                best_val = float("-inf")
                best_id: Optional[str] = None
                st_dp = best_standing_dp[e_seg]
                if st_dp is not None and st_dp[0] > best_val:
                    best_val = st_dp[0]
                    best_id = st_dp[1]
                gs = best_global_seated[e_seg]
                if gs is not None:
                    cand = gs[0] - stand_seat_pen
                    if cand > best_val:
                        best_val = cand
                        best_id = gs[1]
                if best_id is not None:
                    dp[b.block_id] = (b_score + best_val, best_id)

                if require_at_least_one_seat:
                    best_s_val = float("-inf")
                    best_s_id: Optional[str] = None
                    st_s_dp = best_standing_dp_seated[e_seg]
                    if st_s_dp is not None and st_s_dp[0] > best_s_val:
                        best_s_val = st_s_dp[0]
                        best_s_id = st_s_dp[1]
                    if gs is not None:
                        cand = gs[0] - stand_seat_pen
                        if cand > best_s_val:
                            best_s_val = cand
                            best_s_id = gs[1]
                    if best_s_id is not None:
                        dp_seated[b.block_id] = (b_score + best_s_val, best_s_id)
            else:
                cont = _get_seated_continuation(e_seg, b.seat)
                if cont is not None:
                    tot = b_score + cont[0]
                    dp[b.block_id] = (tot, cont[1])
                    if require_at_least_one_seat:
                        dp_seated[b.block_id] = (tot, cont[1])

        # Build boundary tables for s_idx (used when s_idx > 0 as end_seg for earlier blocks)
        if s_idx > 0:
            by_uid: Dict[str, Tuple[float, str, SeatMeta]] = {}
            best_st: Optional[Tuple[float, str]] = None
            best_st_s: Optional[Tuple[float, str]] = None
            best_gs: Optional[Tuple[float, str]] = None
            for b in blocks_by_start[s_idx]:
                dp_entry = dp.get(b.block_id)
                if dp_entry is not None:
                    val_b = dp_entry[0]
                    if b.is_standing:
                        if best_st is None or val_b > best_st[0]:
                            best_st = (val_b, b.block_id)
                    else:
                        if best_gs is None or val_b > best_gs[0]:
                            best_gs = (val_b, b.block_id)
                        prev_u = by_uid.get(b.seat.seat_uid)
                        if prev_u is None or val_b > prev_u[0]:
                            by_uid[b.seat.seat_uid] = (val_b, b.block_id, b.seat)
                if require_at_least_one_seat and b.is_standing:
                    dps_entry = dp_seated.get(b.block_id)
                    if dps_entry is not None and (best_st_s is None or dps_entry[0] > best_st_s[0]):
                        best_st_s = (dps_entry[0], b.block_id)

            best_standing_dp[s_idx] = best_st
            best_standing_dp_seated[s_idx] = best_st_s
            best_global_seated[s_idx] = best_gs
            best_from_by_uid[s_idx] = by_uid

            by_car: Dict[int, List[Tuple[float, str, SeatMeta]]] = {}
            for item in by_uid.values():
                by_car.setdefault(item[2].carriage_no, []).append(item)

            grp_list: List[Tuple[int, float, List[Tuple[float, str, SeatMeta]]]] = []
            grp_map: Dict[int, Tuple[float, List[Tuple[float, str, SeatMeta]]]] = {}
            for c_no, items in by_car.items():
                items.sort(key=lambda x: x[0], reverse=True)
                mx = items[0][0]
                grp_list.append((c_no, mx, items))
                grp_map[c_no] = (mx, items)
            grp_list.sort(key=lambda x: x[1], reverse=True)
            car_groups[s_idx] = grp_list
            car_groups_map[s_idx] = grp_map

    best_total_score = float("-inf")
    best_start_id: Optional[str] = None
    start_table = dp_seated if require_at_least_one_seat else dp

    for b in blocks_by_start[0]:
        entry = start_table.get(b.block_id)
        if entry is not None and entry[0] > best_total_score:
            best_total_score = entry[0]
            best_start_id = b.block_id

    if best_start_id is None:
        return None

    path: List[AvailabilityBlock] = []
    curr_id: Optional[str] = best_start_id
    seated_satisfied = not require_at_least_one_seat
    while curr_id is not None:
        curr_block = block_map[curr_id]
        path.append(curr_block)
        if not curr_block.is_standing:
            seated_satisfied = True
        curr_id = (dp if seated_satisfied else dp_seated)[curr_id][1]

    return best_total_score, path


def find_optimal_path(
    blocks: List[AvailabilityBlock],
    station_names: List[str],
    segment_durations: List[int],
    config: OptimizerConfig,
    excluded_primary_seats: Optional[Set[str]] = None,
    excluded_carriages: Optional[Set[int]] = None,
    require_at_least_one_seat: bool = False,
    privacy_ctx: Optional[Dict[str, Dict[str, Any]]] = None,
    wagon_layouts: Optional[Dict[str, Any]] = None,
    carriage_order: Optional[List[int]] = None,
    _layout_index: Optional[Dict[int, Dict[str, Any]]] = None,
) -> Optional[Tuple[float, List[AvailabilityBlock]]]:
    """
    Rozwiązuje problem najdłuższej (najbardziej opłacalnej) ścieżki w grafie DAG od stacji 0 do N
    za pomocą programowania dynamicznego.
    """
    excluded_seats_set = excluded_primary_seats or set()
    excluded_carriages_set = excluded_carriages or set()
    layout_index = _layout_index if _layout_index is not None else (_build_layout_seat_index(wagon_layouts) if wagon_layouts else None)

    num_segments = len(segment_durations)
    total_trip_min = sum(segment_durations)

    active_blocks = [
        b for b in blocks
        if b.is_standing
        or (b.seat.seat_uid not in excluded_seats_set and b.seat.carriage_no not in excluded_carriages_set)
    ]

    # When MINIMAL_TRANSFERS is active (and we are not in the seated-or-standing fallback pass),
    # prefer a 100% seated path whenever one exists so transfer_mult never pushes the user onto the corridor.
    if config.profile == OptimizationProfile.MINIMAL_TRANSFERS and not require_at_least_one_seat:
        seated_only_blocks = [b for b in active_blocks if not b.is_standing]
        if seated_only_blocks:
            seated_res = find_optimal_path(
                seated_only_blocks,
                station_names,
                segment_durations,
                config,
                excluded_primary_seats=excluded_primary_seats,
                excluded_carriages=excluded_carriages,
                require_at_least_one_seat=True,
                privacy_ctx=privacy_ctx,
                wagon_layouts=wagon_layouts,
                carriage_order=carriage_order,
                _layout_index=layout_index,
            )
            if seated_res is not None:
                return seated_res

    def _score(b: AvailabilityBlock) -> float:
        return score_single_block(
            b,
            total_trip_min,
            num_segments,
            config,
            segment_durations=segment_durations,
            privacy_ctx=privacy_ctx,
        )

    return _run_factored_dag_dp(
        active_blocks=active_blocks,
        num_segments=num_segments,
        score_fn=_score,
        config=config,
        require_at_least_one_seat=require_at_least_one_seat,
        wagon_layouts=wagon_layouts,
        carriage_order=carriage_order,
        layout_index=layout_index,
    )


def solve_top_strategies(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    station_names: List[str],
    segment_durations: List[int],
    config: Optional[OptimizerConfig] = None,
    top_k: int = 3,
    wagon_layouts: Optional[Dict[str, Any]] = None,
    carriage_order: Optional[List[int]] = None,
    departure_times: Optional[List[str]] = None,
    arrival_times: Optional[List[str]] = None,
) -> List[OptimizationStrategy]:
    """
    Główny punkt wejściowy silnika optymalizacji. Zwraca Top K zróżnicowanych strategii podróży.
    """
    if config is None:
        config = OptimizerConfig()

    user_excluded_seats: Set[str] = {str(s).strip() for s in (config.excluded_seats or []) if str(s).strip()}
    user_excluded_carriages: Set[int] = {int(c) for c in (config.excluded_carriages or [])}

    has_any_allowed = any(
        uid in seats_meta
        and uid not in user_excluded_seats
        and seats_meta[uid].carriage_no not in user_excluded_carriages
        and is_seat_allowed(seats_meta[uid].seat_tags, config.seat_filters)
        for uid in availability_matrix
    )
    if availability_matrix and not has_any_allowed:
        return []

    privacy_ctx = _build_privacy_context(
        availability_matrix=availability_matrix,
        seats_meta=seats_meta,
        wagon_layouts=wagon_layouts,
        num_segments=len(segment_durations),
    )
    layout_index = _build_layout_seat_index(wagon_layouts) if wagon_layouts else None
    is_privacy_profile = config.profile == OptimizationProfile.MAX_PRIVACY

    strategies: List[OptimizationStrategy] = []
    excluded_seats: Set[str] = set(user_excluded_seats)
    excluded_carriages: Set[int] = set(user_excluded_carriages)
    seen_signatures: Set[Tuple[Tuple[str, int, int], ...]] = set()

    for rank in range(1, top_k + 1):
        # First attempt with carriage diversity (if we already picked carriages in previous ranks)
        res = None
        prev_had_standing = any(s.total_standing_min > 0 for s in strategies)
        if excluded_carriages != user_excluded_carriages:
            pruned_div = _prune_equivalent_seats(
                availability_matrix,
                seats_meta,
                excluded_seats,
                excluded_carriages,
                config.seat_filters,
                privacy_ctx=privacy_ctx,
                preserve_privacy_distinct=is_privacy_profile,
                wagon_layouts=wagon_layouts,
            )
            if pruned_div:
                blocks_div = generate_candidate_blocks(pruned_div, seats_meta, segment_durations)
                candidate = find_optimal_path(
                    blocks_div,
                    station_names,
                    segment_durations,
                    config,
                    privacy_ctx=privacy_ctx,
                    wagon_layouts=wagon_layouts,
                    carriage_order=carriage_order,
                    _layout_index=layout_index,
                )
                if (
                    candidate is not None
                    and prev_had_standing
                    and all(b.is_standing for b in candidate[1])
                    and any(not b.is_standing for b in blocks_div)
                ):
                    candidate = find_optimal_path(
                        blocks_div,
                        station_names,
                        segment_durations,
                        config,
                        require_at_least_one_seat=True,
                        privacy_ctx=privacy_ctx,
                        wagon_layouts=wagon_layouts,
                        carriage_order=carriage_order,
                        _layout_index=layout_index,
                    )
                if candidate is not None and any(not b.is_standing for b in candidate[1]):
                    # Only accept carriage-diverse candidate if it doesn't force standing when seated strategies exist
                    has_standing = any(b.is_standing for b in candidate[1])
                    if not has_standing or prev_had_standing:
                        res = candidate

        # Fallback: exclude previously chosen primary seats + ALWAYS enforce user-excluded carriages
        if res is None:
            pruned = _prune_equivalent_seats(
                availability_matrix,
                seats_meta,
                excluded_seats,
                user_excluded_carriages,
                config.seat_filters,
                privacy_ctx=privacy_ctx,
                preserve_privacy_distinct=is_privacy_profile,
                wagon_layouts=wagon_layouts,
            )
            blocks = generate_candidate_blocks(pruned, seats_meta, segment_durations)
            res = find_optimal_path(
                blocks,
                station_names,
                segment_durations,
                config,
                privacy_ctx=privacy_ctx,
                wagon_layouts=wagon_layouts,
                carriage_order=carriage_order,
                _layout_index=layout_index,
            )
            if (
                res is not None
                and all(b.is_standing for b in res[1])
                and any(not b.is_standing for b in blocks)
            ):
                res = find_optimal_path(
                    blocks,
                    station_names,
                    segment_durations,
                    config,
                    require_at_least_one_seat=True,
                    privacy_ctx=privacy_ctx,
                    wagon_layouts=wagon_layouts,
                    carriage_order=carriage_order,
                    _layout_index=layout_index,
                )

        if res is None:
            break

        total_score, path = res
        path = _merge_consecutive_standing_blocks(path)
        sig = tuple((b.seat.seat_uid, b.start_seg, b.end_seg) for b in path)
        if sig in seen_signatures:
            break
        seen_signatures.add(sig)

        steps: List[PathStep] = []
        carriages_used: List[int] = []
        standing_min = 0

        for idx, b in enumerate(path):
            if b.is_standing:
                standing_min += b.duration_min
            else:
                if b.seat.carriage_no not in carriages_used:
                    carriages_used.append(b.seat.carriage_no)

            instruction = None
            if idx > 0:
                prev_b = path[idx - 1]
                st_name = station_names[b.start_seg]
                if b.is_standing:
                    instruction = f"Na stacji {st_name} zwolnij miejsce {prev_b.seat.seat_no} (przejdź na korytarz na {b.duration_min} min)."
                elif prev_b.is_standing:
                    instruction = f"Na stacji {st_name} zajmij miejsce {b.seat.seat_no} w wagonie {b.seat.carriage_no}."
                elif prev_b.seat.carriage_no == b.seat.carriage_no:
                    instruction = f"Na stacji {st_name} przesiądź się w tym samym wagonie ({b.seat.carriage_no}) z miejsca {prev_b.seat.seat_no} na miejsce {b.seat.seat_no}."
                else:
                    instruction = f"Na stacji {st_name} przejdź z wagonu {prev_b.seat.carriage_no} (m. {prev_b.seat.seat_no}) do wagonu {b.seat.carriage_no} na miejsce {b.seat.seat_no}."

            alt_metas: List[SeatMeta] = []
            if not b.is_standing:
                for o_uid, o_vec in availability_matrix.items():
                    if o_uid != b.seat.seat_uid and o_uid not in user_excluded_seats:
                        o_meta = seats_meta.get(o_uid)
                        if (
                            o_meta
                            and o_meta.carriage_no == b.seat.carriage_no
                            and o_meta.carriage_no not in user_excluded_carriages
                            and is_seat_allowed(o_meta.seat_tags, config.seat_filters)
                        ):
                            if all(o_vec[k] == 1 for k in range(b.start_seg, b.end_seg)):
                                alt_metas.append(o_meta)

            sorted_alts = [
                m.seat_no
                for m in sorted(
                    alt_metas,
                    key=lambda m: (seat_priority_tier(m.seat_tags), int(m.seat_no) if m.seat_no.isdigit() else 999),
                )
            ]

            comp_no = b.seat.compartment_no
            if comp_no is None and b.seat.seat_no.isdigit():
                s_int = int(b.seat.seat_no)
                comp_no = s_int // 10 if s_int >= 10 else 1

            adj_ratio, comp_ratio, p_label = _compute_block_privacy_metrics(
                b, segment_durations, privacy_ctx
            )
            step_dep, step_arr = _resolve_step_times(
                b.start_seg, b.end_seg, b.duration_min, departure_times, arrival_times
            )

            steps.append(
                PathStep(
                    seat_uid=b.seat.seat_uid,
                    carriage_no=b.seat.carriage_no,
                    seat_no=b.seat.seat_no,
                    from_station_idx=b.start_seg,
                    to_station_idx=b.end_seg,
                    from_station_name=station_names[b.start_seg],
                    to_station_name=station_names[b.end_seg],
                    duration_min=b.duration_min,
                    departure_time=step_dep,
                    arrival_time=step_arr,
                    is_standing=b.is_standing,
                    transfer_instruction=instruction,
                    compartment=comp_no,
                    seat_tags=list(b.seat.seat_tags),
                    alternative_seats_in_same_carriage=sorted_alts,
                    adjacent_free_ratio=adj_ratio,
                    compartment_free_ratio=comp_ratio,
                    privacy_label=p_label,
                )
            )

        non_standing_blocks = [b for b in path if not b.is_standing]
        if non_standing_blocks:
            longest_block = max(non_standing_blocks, key=lambda x: x.duration_min)
            excluded_seats.add(longest_block.seat.seat_uid)
            # Encourage carriage diversity in subsequent ranks
            if len(carriages_used) == 1:
                excluded_carriages.add(carriages_used[0])
        else:
            break

        transfers_count = max(0, len(non_standing_blocks) - 1)
        if transfers_count == 0 and standing_min == 0:
            title = "100% trasy bez przesiadek"
        elif len(carriages_used) == 1 and standing_min == 0:
            title = f"Przesiadka w tym samym wagonie (Wagon {carriages_used[0]}, {format_transfers_pl(transfers_count)})"
        elif standing_min > 0 and transfers_count == 0:
            title = f"1 miejsce siedzące + korytarz ({standing_min} min)"
        elif standing_min > 0:
            title = f"Optymalna kombinacja ({format_transfers_pl(transfers_count)}, korytarz {standing_min} min)"
        else:
            title = f"Optymalna kombinacja ({format_transfers_pl(transfers_count)})"

        tickets_to_buy: List[str] = []
        purchase_instructions: List[str] = []
        ticket_nr = 1
        for s in steps:
            if not s.is_standing:
                tickets_to_buy.append(
                    f"Bilet {ticket_nr}: {s.from_station_name} -> {s.to_station_name} (Wagon {s.carriage_no}, Miejsce {s.seat_no})"
                )
                instr = f"Krok {ticket_nr}: Kup bilet na odcinek {s.from_station_name} -> {s.to_station_name}: wybierz Wagon {s.carriage_no}, Miejsce {s.seat_no}"
                if s.alternative_seats_in_same_carriage:
                    instr += f" (lub inne wolne w tym wagonie: {', '.join('m' + x for x in s.alternative_seats_in_same_carriage[:3])})"
                purchase_instructions.append(instr)
                ticket_nr += 1
            else:
                purchase_instructions.append(
                    f"Odcinek {s.from_station_name} -> {s.to_station_name}: brak miejsc siedzących – przejście na korytarz ({s.duration_min} min)"
                )

        strategies.append(
            OptimizationStrategy(
                rank=rank,
                title=title,
                total_score=round(total_score, 2),
                transfers_count=transfers_count,
                total_standing_min=standing_min,
                carriages_used=carriages_used,
                steps=steps,
                tickets_to_buy=tickets_to_buy,
                purchase_instructions=purchase_instructions,
            )
        )

    return strategies


def _format_passengers_pl(count: int) -> str:
    n = int(count)
    if n == 1:
        return "1 osoba"
    if 2 <= (n % 10) <= 4 and not (12 <= (n % 100) <= 14):
        return f"{n} osoby"
    return f"{n} osób"


def _build_neighbor_uid_map(
    seats_meta: Dict[str, SeatMeta],
    wagon_layouts: Optional[Dict[str, Any]],
) -> Dict[str, Set[str]]:
    nbr_map: Dict[str, Set[str]] = {}
    layouts = wagon_layouts or {}
    for c_key, lay in layouts.items():
        if not isinstance(lay, dict):
            continue
        try:
            c_no = int(lay.get("carriage_no") if lay.get("carriage_no") is not None else c_key)
        except (TypeError, ValueError):
            continue
        for s_entry in lay.get("seats") or []:
            if not isinstance(s_entry, dict):
                continue
            s_no = str(s_entry.get("seat_no") or "").strip()
            if not s_no:
                continue
            uid = f"{c_no}_{s_no}"
            nbrs = {f"{c_no}_{n}" for n in (s_entry.get("neighbors") or []) if str(n).strip()}
            nbr_map[uid] = nbrs

    # Fallback compartment neighbors for any seat missing from wagon_layouts
    by_comp: Dict[Tuple[int, int], List[str]] = {}
    for uid, meta in seats_meta.items():
        comp = meta.compartment_no
        if comp is None and meta.seat_no.isdigit():
            n = int(meta.seat_no)
            comp = n // 10 if n >= 10 else 1
        if comp is not None:
            by_comp.setdefault((meta.carriage_no, comp), []).append(meta.seat_no)

    for uid, meta in seats_meta.items():
        if uid in nbr_map:
            continue
        comp = meta.compartment_no
        if comp is None and meta.seat_no.isdigit():
            n = int(meta.seat_no)
            comp = n // 10 if n >= 10 else 1
        if comp is not None:
            comp_nos = by_comp.get((meta.carriage_no, comp), [])
            nbr_map[uid] = {f"{meta.carriage_no}_{n}" for n in _pkp_compartment_neighbors(meta.seat_no, comp_nos)}
        else:
            nbr_map[uid] = set()
    return nbr_map


def _seat_sort_key(uid: str, seats_meta: Dict[str, SeatMeta]) -> Tuple[int, int, str]:
    m = seats_meta[uid]
    return (m.carriage_no, int(m.seat_no) if m.seat_no.isdigit() else 999, m.seat_no)


def _evaluate_cluster_proximity(
    uids: List[str],
    seats_meta: Dict[str, SeatMeta],
    nbr_map: Dict[str, Set[str]],
    carriage_order: Optional[List[int]] = None,
) -> Tuple[int, float, str]:
    """
    Returns (proximity_tier, bonus_points, Polish proximity_label) for a K-seat group:
      tier 0: directly adjacent / connected neighbors in same carriage ("Obok siebie")
      tier 1: all seats in the same compartment ("Ten sam przedział")
      tier 2: all seats in the same carriage ("Ten sam wagon")
      tier 3: adjacent/nearby carriages ("Sąsiednie wagony" / "Różne wagony")
    """
    metas = [seats_meta[u] for u in uids]
    carriages = {m.carriage_no for m in metas}
    comps = {
        (m.compartment_no if m.compartment_no is not None else (int(m.seat_no) // 10 if m.seat_no.isdigit() and int(m.seat_no) >= 10 else 1))
        for m in metas
    }
    uid_set = set(uids)

    if len(carriages) == 1:
        # Count how many seats in the cluster have at least one direct neighbor inside the cluster
        connected = sum(1 for u in uids if bool(nbr_map.get(u, set()) & uid_set))
        if len(uids) == 2 and connected == 2:
            return 0, 1650.0, "Obok siebie"
        if len(uids) >= 3 and connected >= len(uids) - 1 and len(comps) <= 2:
            if len(comps) == 1:
                return 0, 1650.0, "Obok siebie (1 przedział)"
            return 0, 1500.0, "Obok siebie"
        if len(comps) == 1:
            return 1, 1350.0, "Ten sam przedział"
        return 2, 900.0, "Ten sam wagon"

    if carriage_order and all(c in carriage_order for c in carriages):
        indices = [carriage_order.index(c) for c in carriages]
        span = max(indices) - min(indices)
    else:
        span = max(carriages) - min(carriages)
    if span <= 1:
        return 3, 120.0, "Sąsiednie wagony"
    return 3, -400.0, "Różne wagony"


def _pick_best_cluster_in_pool(
    pool_uids: List[str],
    k: int,
    seats_meta: Dict[str, SeatMeta],
    nbr_map: Dict[str, Set[str]],
    carriage_order: Optional[List[int]] = None,
) -> Optional[Tuple[List[str], int, float, str]]:
    """
    Finds the tightest K-seat cluster inside pool_uids (typically seats in one carriage).
    Fast greedy expansion from distinct compartment/neighbor seeds (<1 ms).
    """
    if len(pool_uids) < k:
        return None
    pool_set = set(pool_uids)
    ordered_pool = sorted(pool_uids, key=lambda u: (seat_priority_tier(seats_meta[u].seat_tags), _seat_sort_key(u, seats_meta)))

    # Pick up to 16 diverse seeds (one per compartment + first few)
    seeds: List[str] = []
    seen_comp = set()
    for u in ordered_pool:
        m = seats_meta[u]
        comp = m.compartment_no if m.compartment_no is not None else (int(m.seat_no) // 10 if m.seat_no.isdigit() and int(m.seat_no) >= 10 else 1)
        if (m.carriage_no, comp) not in seen_comp or len(seeds) < 4:
            seen_comp.add((m.carriage_no, comp))
            seeds.append(u)
        if len(seeds) >= 16:
            break

    best_choice: Optional[Tuple[Tuple[int, float, float], List[str], int, float, str]] = None
    for seed in seeds:
        chosen = [seed]
        chosen_set = {seed}
        seed_m = seats_meta[seed]
        seed_comp = seed_m.compartment_no if seed_m.compartment_no is not None else (int(seed_m.seat_no) // 10 if seed_m.seat_no.isdigit() and int(seed_m.seat_no) >= 10 else 1)

        while len(chosen) < k:
            # Prefer direct neighbor of any already-chosen seat, then same compartment, then closest seat number in same carriage
            best_next = None
            best_next_rank = (99, 99, 9999, 9999)
            for cand in ordered_pool:
                if cand in chosen_set:
                    continue
                cm = seats_meta[cand]
                c_comp = cm.compartment_no if cm.compartment_no is not None else (int(cm.seat_no) // 10 if cm.seat_no.isdigit() and int(cm.seat_no) >= 10 else 1)
                is_direct_nbr = 0 if (nbr_map.get(cand, set()) & chosen_set) else 1
                same_comp = 0 if (cm.carriage_no == seed_m.carriage_no and c_comp == seed_comp) else 1
                if carriage_order and cm.carriage_no in carriage_order and seed_m.carriage_no in carriage_order:
                    car_diff = abs(carriage_order.index(cm.carriage_no) - carriage_order.index(seed_m.carriage_no))
                else:
                    car_diff = abs(cm.carriage_no - seed_m.carriage_no)
                seat_diff = abs((int(cm.seat_no) if cm.seat_no.isdigit() else 999) - (int(seed_m.seat_no) if seed_m.seat_no.isdigit() else 0))
                tier_pen = seat_priority_tier(cm.seat_tags)
                rank_tuple = (is_direct_nbr, same_comp, car_diff * 100 + tier_pen * 10, seat_diff)
                if rank_tuple < best_next_rank:
                    best_next_rank = rank_tuple
                    best_next = cand
            if best_next is None:
                break
            chosen.append(best_next)
            chosen_set.add(best_next)

        if len(chosen) < k:
            continue
        chosen.sort(key=lambda u: _seat_sort_key(u, seats_meta))
        tier, bonus, label = _evaluate_cluster_proximity(chosen, seats_meta, nbr_map, carriage_order=carriage_order)
        avg_tier_pen = sum(seat_tier_penalty(seats_meta[u].seat_tags) for u in chosen) / k
        score_key = (-tier, bonus - avg_tier_pen, -sum(int(seats_meta[u].seat_no) if seats_meta[u].seat_no.isdigit() else 999 for u in chosen))
        if best_choice is None or score_key > best_choice[0]:
            best_choice = (score_key, chosen, tier, bonus, label)

    if best_choice is None:
        return None
    return best_choice[1], best_choice[2], best_choice[3], best_choice[4]


def _solve_group_together(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    station_names: List[str],
    segment_durations: List[int],
    config: OptimizerConfig,
    passenger_count: int,
    top_k: int,
    wagon_layouts: Optional[Dict[str, Any]],
    carriage_order: Optional[List[int]] = None,
    departure_times: Optional[List[str]] = None,
    arrival_times: Optional[List[str]] = None,
) -> List[OptimizationStrategy]:
    num_segments = len(segment_durations)
    total_trip_min = max(1, sum(segment_durations))
    nbr_map = _build_neighbor_uid_map(seats_meta, wagon_layouts)
    layout_index = _build_layout_seat_index(wagon_layouts) if wagon_layouts else None
    user_excluded_seats: Set[str] = {str(s).strip() for s in (config.excluded_seats or []) if str(s).strip()}
    user_excluded_carriages: Set[int] = {int(c) for c in (config.excluded_carriages or [])}

    allowed_uids = [
        uid for uid in availability_matrix
        if uid in seats_meta
        and uid not in user_excluded_seats
        and seats_meta[uid].carriage_no not in user_excluded_carriages
        and is_seat_allowed(seats_meta[uid].seat_tags, config.seat_filters)
    ]
    if availability_matrix and not allowed_uids:
        return []

    strategies: List[OptimizationStrategy] = []
    excluded_uids: Set[str] = set()
    seen_sigs: Set[Tuple[Any, ...]] = set()

    for rank in range(1, top_k + 1):
        # Generate group candidate blocks for each [i, j) using incremental intersection
        group_blocks: List[Dict[str, Any]] = []
        active_uids = [u for u in allowed_uids if u not in excluded_uids]
        for i in range(num_segments):
            dur = 0
            free_here = [
                u for u in active_uids
                if i < len(availability_matrix[u]) and availability_matrix[u][i] == 1
            ]
            for j in range(i + 1, num_segments + 1):
                if j > i + 1:
                    seg_idx = j - 1
                    free_here = [
                        u for u in free_here
                        if seg_idx < len(availability_matrix[u]) and availability_matrix[u][seg_idx] == 1
                    ]
                dur += segment_durations[j - 1]
                if len(free_here) < passenger_count:
                    break

                by_car: Dict[int, List[str]] = {}
                for u in free_here:
                    by_car.setdefault(seats_meta[u].carriage_no, []).append(u)

                found_same_car = False
                for c_no, c_uids in sorted(by_car.items()):
                    if len(c_uids) >= passenger_count:
                        cl = _pick_best_cluster_in_pool(
                            c_uids,
                            passenger_count,
                            seats_meta,
                            nbr_map,
                            carriage_order=carriage_order,
                        )
                        if cl is not None:
                            uids_cl, tier, bonus, label = cl
                            found_same_car = True
                            group_blocks.append({
                                "id": f"G_{c_no}_{'_'.join(uids_cl)}_{i}_{j}",
                                "uids": uids_cl,
                                "carriage_no": c_no,
                                "start_seg": i,
                                "end_seg": j,
                                "duration_min": dur,
                                "is_standing": False,
                                "proximity_tier": tier,
                                "proximity_bonus": bonus,
                                "proximity_label": label,
                            })
                if not found_same_car:
                    cl = _pick_best_cluster_in_pool(
                        free_here,
                        passenger_count,
                        seats_meta,
                        nbr_map,
                        carriage_order=carriage_order,
                    )
                    if cl is not None:
                        uids_cl, tier, bonus, label = cl
                        lead_car = seats_meta[uids_cl[0]].carriage_no
                        group_blocks.append({
                            "id": f"GM_{'_'.join(uids_cl)}_{i}_{j}",
                            "uids": uids_cl,
                            "carriage_no": lead_car,
                            "start_seg": i,
                            "end_seg": j,
                            "duration_min": dur,
                            "is_standing": False,
                            "proximity_tier": tier,
                            "proximity_bonus": bonus,
                            "proximity_label": label,
                        })

        # Standing fallback for single segments
        for i in range(num_segments):
            group_blocks.append({
                "id": f"GSTAND_{i}_{i+1}",
                "uids": [],
                "carriage_no": 0,
                "start_seg": i,
                "end_seg": i + 1,
                "duration_min": segment_durations[i],
                "is_standing": True,
                "proximity_tier": 9,
                "proximity_bonus": 0.0,
                "proximity_label": None,
            })

        by_start: Dict[int, List[Dict[str, Any]]] = {i: [] for i in range(num_segments)}
        bmap: Dict[str, Dict[str, Any]] = {}
        for gb in group_blocks:
            by_start[gb["start_seg"]].append(gb)
            bmap[gb["id"]] = gb

        def _score_gb(gb: Dict[str, Any]) -> float:
            if gb["is_standing"]:
                return -config.p_standing_per_min * gb["duration_min"]
            ratio = gb["duration_min"] / float(total_trip_min)
            sc = config.w_duration * (ratio ** 1.6)
            if gb["end_seg"] == num_segments:
                sc += config.w_final_bonus * ratio
            sc += gb["proximity_bonus"] * ratio
            avg_pen = sum(seat_tier_penalty(seats_meta[u].seat_tags) for u in gb["uids"]) / max(1, len(gb["uids"]))
            sc -= avg_pen
            return sc

        def _gb_transfer_pen(a: Dict[str, Any], b: Dict[str, Any]) -> float:
            if a["is_standing"] and b["is_standing"]:
                return 0.0
            if a["is_standing"] or b["is_standing"]:
                return config.p_base_transfer + 100.0
            if a["uids"] == b["uids"]:
                return 0.0
            lead_a = seats_meta[a["uids"][0]]
            lead_b = seats_meta[b["uids"][0]]
            return calculate_transfer_penalty(
                lead_a,
                lead_b,
                False,
                config,
                wagon_layouts=wagon_layouts,
                carriage_order=carriage_order,
                _layout_index=layout_index,
            )

        dp: Dict[str, Tuple[float, Optional[str]]] = {}
        for s_idx in range(num_segments - 1, -1, -1):
            for gb in by_start[s_idx]:
                sc = _score_gb(gb)
                if gb["end_seg"] == num_segments:
                    dp[gb["id"]] = (sc, None)
                    continue
                best_val = -1e12
                best_nxt = None
                for nxt in by_start[gb["end_seg"]]:
                    if not gb["is_standing"] and not nxt["is_standing"] and gb["uids"] == nxt["uids"]:
                        continue
                    if nxt["id"] in dp:
                        val = sc - _gb_transfer_pen(gb, nxt) + dp[nxt["id"]][0]
                        if val > best_val:
                            best_val = val
                            best_nxt = nxt["id"]
                if best_nxt is not None:
                    dp[gb["id"]] = (best_val, best_nxt)

        best_total = -1e12
        best_start_id = None
        for gb in by_start[0]:
            if gb["id"] in dp and dp[gb["id"]][0] > best_total:
                best_total = dp[gb["id"]][0]
                best_start_id = gb["id"]
        if best_start_id is None:
            break

        raw_path: List[Dict[str, Any]] = []
        curr = best_start_id
        while curr is not None:
            raw_path.append(bmap[curr])
            curr = dp[curr][1]

        # Merge consecutive standing blocks
        path: List[Dict[str, Any]] = []
        for gb in raw_path:
            if gb["is_standing"] and path and path[-1]["is_standing"]:
                path[-1] = {
                    **path[-1],
                    "end_seg": gb["end_seg"],
                    "duration_min": path[-1]["duration_min"] + gb["duration_min"],
                }
            else:
                path.append(gb)

        sig = tuple((tuple(g["uids"]), g["start_seg"], g["end_seg"]) for g in path)
        if sig in seen_sigs:
            break
        seen_sigs.add(sig)

        steps: List[PathStep] = []
        carriages_used: List[int] = []
        standing_min = 0
        passenger_steps_map: Dict[int, List[Dict[str, Any]]] = {p: [] for p in range(1, passenger_count + 1)}
        purchase_instructions: List[str] = []
        tickets_to_buy: List[str] = []
        ticket_nr = 1

        for idx, gb in enumerate(path):
            from_name = station_names[gb["start_seg"]]
            to_name = station_names[gb["end_seg"]]
            step_dep, step_arr = _resolve_step_times(
                gb["start_seg"], gb["end_seg"], gb["duration_min"], departure_times, arrival_times
            )
            if gb["is_standing"]:
                standing_min += gb["duration_min"]
                steps.append(
                    PathStep(
                        seat_uid="STANDING",
                        carriage_no=0,
                        seat_no="KORYTARZ",
                        from_station_idx=gb["start_seg"],
                        to_station_idx=gb["end_seg"],
                        from_station_name=from_name,
                        to_station_name=to_name,
                        duration_min=gb["duration_min"],
                        departure_time=step_dep,
                        arrival_time=step_arr,
                        is_standing=True,
                        passenger_index=0,
                    )
                )
                for p in range(1, passenger_count + 1):
                    passenger_steps_map[p].append({
                        "carriage_no": 0,
                        "seat_no": "KORYTARZ",
                        "seat_uid": "STANDING",
                        "from_station_name": from_name,
                        "to_station_name": to_name,
                        "duration_min": gb["duration_min"],
                        "departure_time": step_dep,
                        "arrival_time": step_arr,
                        "is_standing": True,
                    })
                purchase_instructions.append(
                    f"Odcinek {from_name} -> {to_name}: brak {passenger_count} wolnych miejsc razem – korytarz ({gb['duration_min']} min)"
                )
                continue

            uids = gb["uids"]
            metas = [seats_meta[u] for u in uids]
            distinct_cars = sorted({m.carriage_no for m in metas})
            for c in distinct_cars:
                if c not in carriages_used:
                    carriages_used.append(c)

            if len(distinct_cars) == 1:
                seat_no_label = ", ".join(m.seat_no for m in metas)
                car_no = distinct_cars[0]
            else:
                seat_no_label = ", ".join(f"W{m.carriage_no} m.{m.seat_no}" for m in metas)
                car_no = distinct_cars[0]

            merged_tags: List[str] = []
            for m in metas:
                for t in m.seat_tags:
                    if t not in merged_tags:
                        merged_tags.append(t)

            comps = {
                (m.compartment_no if m.compartment_no is not None else (int(m.seat_no) // 10 if m.seat_no.isdigit() and int(m.seat_no) >= 10 else 1))
                for m in metas
            }
            comp_no = next(iter(comps)) if len(comps) == 1 else None

            transfer_instr = None
            if idx > 0 and not path[idx - 1]["is_standing"]:
                prev_cars = sorted({seats_meta[u].carriage_no for u in path[idx - 1]["uids"] if u in seats_meta})
                if len(distinct_cars) == 1 and len(prev_cars) == 1 and prev_cars[0] == car_no:
                    transfer_instr = f"Na stacji {from_name} przesiądźcie się razem w wagonie {car_no} na miejsca: {seat_no_label}."
                elif len(distinct_cars) == 1:
                    transfer_instr = f"Na stacji {from_name} przejdźcie razem do wagonu {car_no} na miejsca: {seat_no_label}."
                else:
                    transfer_instr = f"Na stacji {from_name} przesiadka grupy na miejsca: {seat_no_label}."

            steps.append(
                PathStep(
                    seat_uid=uids[0],
                    carriage_no=car_no,
                    seat_no=seat_no_label,
                    from_station_idx=gb["start_seg"],
                    to_station_idx=gb["end_seg"],
                    from_station_name=from_name,
                    to_station_name=to_name,
                    duration_min=gb["duration_min"],
                    departure_time=step_dep,
                    arrival_time=step_arr,
                    is_standing=False,
                    transfer_instruction=transfer_instr,
                    compartment=comp_no,
                    seat_tags=merged_tags,
                    passenger_index=0,
                    group_seats=[m.seat_no for m in metas],
                    group_seat_uids=list(uids),
                    proximity_label=gb["proximity_label"],
                )
            )
            for p_idx, m in enumerate(metas, start=1):
                passenger_steps_map[p_idx].append({
                    "carriage_no": m.carriage_no,
                    "seat_no": m.seat_no,
                    "seat_uid": m.seat_uid,
                    "from_station_name": from_name,
                    "to_station_name": to_name,
                    "duration_min": gb["duration_min"],
                    "departure_time": step_dep,
                    "arrival_time": step_arr,
                    "is_standing": False,
                })

            prox_suffix = f" ({gb['proximity_label']})" if gb["proximity_label"] else ""
            if len(distinct_cars) == 1:
                tickets_to_buy.append(
                    f"Krok {ticket_nr} ({passenger_count} bilety): {from_name} -> {to_name} (Wagon {car_no}, miejsca: {seat_no_label}){prox_suffix}"
                )
                purchase_instructions.append(
                    f"Krok {ticket_nr} ({passenger_count} osoby razem): {from_name} -> {to_name}: Wagon {car_no}, miejsca {seat_no_label}{prox_suffix}"
                )
            else:
                tickets_to_buy.append(
                    f"Krok {ticket_nr} ({passenger_count} bilety): {from_name} -> {to_name} ({seat_no_label}){prox_suffix}"
                )
                purchase_instructions.append(
                    f"Krok {ticket_nr} ({passenger_count} osoby): {from_name} -> {to_name}: {seat_no_label}{prox_suffix}"
                )
            ticket_nr += 1

        seated_blocks = [g for g in path if not g["is_standing"]]
        transfers_count = max(0, len(seated_blocks) - 1)
        if seated_blocks:
            longest_gb = max(seated_blocks, key=lambda g: g["duration_min"])
            for u in longest_gb["uids"]:
                excluded_uids.add(u)
        else:
            break

        best_prox = seated_blocks[0]["proximity_label"] if seated_blocks else "Korytarz"
        if transfers_count == 0 and standing_min == 0:
            title = f"{_format_passengers_pl(passenger_count)} razem · bez przesiadek"
        elif standing_min == 0:
            title = f"{_format_passengers_pl(passenger_count)} razem · {format_transfers_pl(transfers_count)}"
        else:
            title = f"{_format_passengers_pl(passenger_count)} razem · {format_transfers_pl(transfers_count)}, korytarz {standing_min} min"

        passenger_plans = [
            {
                "passenger_index": p,
                "transfers_count": transfers_count,
                "standing_min": standing_min,
                "steps": passenger_steps_map[p],
            }
            for p in range(1, passenger_count + 1)
        ]

        strategies.append(
            OptimizationStrategy(
                rank=rank,
                title=title,
                total_score=round(best_total, 2),
                transfers_count=transfers_count,
                total_standing_min=standing_min,
                carriages_used=carriages_used,
                steps=steps,
                tickets_to_buy=tickets_to_buy,
                purchase_instructions=purchase_instructions,
                passenger_count=passenger_count,
                group_mode="TOGETHER",
                group_summary=f"{_format_passengers_pl(passenger_count)} · {best_prox}",
                passenger_plans=passenger_plans,
            )
        )

    return strategies


def _solve_group_split_allowed(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    station_names: List[str],
    segment_durations: List[int],
    config: OptimizerConfig,
    passenger_count: int,
    top_k: int,
    wagon_layouts: Optional[Dict[str, Any]],
    carriage_order: Optional[List[int]] = None,
    departure_times: Optional[List[str]] = None,
    arrival_times: Optional[List[str]] = None,
) -> List[OptimizationStrategy]:
    """
    Finds longest-seat individual paths for K passengers (disjoint seats per segment),
    giving a gentle proximity tie-breaker toward Passenger 1 without ever adding extra transfers.
    """
    num_segments = len(segment_durations)
    total_trip_min = max(1, sum(segment_durations))
    nbr_map = _build_neighbor_uid_map(seats_meta, wagon_layouts)
    layout_index = _build_layout_seat_index(wagon_layouts) if wagon_layouts else None
    user_excluded_seats: Set[str] = {str(s).strip() for s in (config.excluded_seats or []) if str(s).strip()}
    user_excluded_carriages: Set[int] = {int(c) for c in (config.excluded_carriages or [])}

    has_any_allowed = any(
        uid in seats_meta
        and uid not in user_excluded_seats
        and seats_meta[uid].carriage_no not in user_excluded_carriages
        and is_seat_allowed(seats_meta[uid].seat_tags, config.seat_filters)
        for uid in availability_matrix
    )
    if availability_matrix and not has_any_allowed:
        return []

    strategies: List[OptimizationStrategy] = []
    banned_first_seats: Set[str] = set()

    for rank in range(1, top_k + 1):
        # Deep-copy mutable availability matrix for sequential disjoint allocation
        rem_matrix: Dict[str, List[int]] = {
            uid: list(vec) for uid, vec in availability_matrix.items()
            if uid not in banned_first_seats
            and uid not in user_excluded_seats
            and uid in seats_meta
            and seats_meta[uid].carriage_no not in user_excluded_carriages
        }

        all_steps: List[PathStep] = []
        passenger_plans: List[Dict[str, Any]] = []
        carriages_used: List[int] = []
        total_transfers = 0
        total_standing = 0
        total_score_acc = 0.0
        tickets_to_buy: List[str] = []
        purchase_instructions: List[str] = []

        # Track seats chosen by earlier passengers per segment for proximity tie-breaker
        anchor_by_seg: Dict[int, List[str]] = {i: [] for i in range(num_segments)}
        first_person_primary_uid: Optional[str] = None

        for p_idx in range(1, passenger_count + 1):
            # Prune and solve for this passenger with proximity tie-breaker
            pruned = _prune_equivalent_seats(
                rem_matrix,
                seats_meta,
                set(),
                set(),
                config.seat_filters,
                preserve_privacy_distinct=(p_idx > 1),
                wagon_layouts=wagon_layouts,
            )
            blocks = generate_candidate_blocks(pruned, seats_meta, segment_durations)

            def _score_p_block(b: AvailabilityBlock) -> float:
                sc = score_single_block(b, total_trip_min, num_segments, config)
                if b.is_standing or p_idx == 1:
                    return sc
                prox_bonus = 0.0
                b_nbrs = nbr_map.get(b.seat.seat_uid, set())
                b_comp = b.seat.compartment_no if b.seat.compartment_no is not None else (
                    int(b.seat.seat_no) // 10 if b.seat.seat_no.isdigit() and int(b.seat.seat_no) >= 10 else 1
                )
                seg_cnt = max(1, b.end_seg - b.start_seg)
                for s_k in range(b.start_seg, b.end_seg):
                    anchors = anchor_by_seg[s_k]
                    if not anchors:
                        continue
                    if any(a_uid in b_nbrs for a_uid in anchors):
                        prox_bonus += 90.0 / seg_cnt
                    elif any(
                        seats_meta[a_uid].carriage_no == b.seat.carriage_no
                        and (seats_meta[a_uid].compartment_no or (int(seats_meta[a_uid].seat_no) // 10 if seats_meta[a_uid].seat_no.isdigit() else 1)) == b_comp
                        for a_uid in anchors
                    ):
                        prox_bonus += 60.0 / seg_cnt
                    elif any(seats_meta[a_uid].carriage_no == b.seat.carriage_no for a_uid in anchors):
                        prox_bonus += 30.0 / seg_cnt
                return sc + prox_bonus

            res_p = _run_factored_dag_dp(
                active_blocks=blocks,
                num_segments=num_segments,
                score_fn=_score_p_block,
                config=config,
                require_at_least_one_seat=False,
                wagon_layouts=wagon_layouts,
                carriage_order=carriage_order,
                layout_index=layout_index,
            )
            if res_p is None:
                break

            best_tot, raw_p_path = res_p
            p_path = _merge_consecutive_standing_blocks(raw_p_path)
            total_score_acc += best_tot

            p_seated = [b for b in p_path if not b.is_standing]
            p_transfers = max(0, len(p_seated) - 1)
            p_standing = sum(b.duration_min for b in p_path if b.is_standing)
            total_transfers += p_transfers
            total_standing += p_standing

            if p_idx == 1 and p_seated:
                first_person_primary_uid = max(p_seated, key=lambda x: x.duration_min).seat.seat_uid

            p_plan_steps: List[Dict[str, Any]] = []
            for b in p_path:
                from_name = station_names[b.start_seg]
                to_name = station_names[b.end_seg]
                if not b.is_standing:
                    if b.seat.carriage_no not in carriages_used:
                        carriages_used.append(b.seat.carriage_no)
                    # Reserve seat on [start_seg, end_seg) so subsequent passengers cannot take it
                    for s_k in range(b.start_seg, b.end_seg):
                        if b.seat.seat_uid in rem_matrix and s_k < len(rem_matrix[b.seat.seat_uid]):
                            rem_matrix[b.seat.seat_uid][s_k] = 0
                        anchor_by_seg[s_k].append(b.seat.seat_uid)

                comp_no = b.seat.compartment_no
                if comp_no is None and b.seat.seat_no.isdigit():
                    s_int = int(b.seat.seat_no)
                    comp_no = s_int // 10 if s_int >= 10 else 1

                step_dep, step_arr = _resolve_step_times(
                    b.start_seg, b.end_seg, b.duration_min, departure_times, arrival_times
                )
                step_obj = PathStep(
                    seat_uid=b.seat.seat_uid,
                    carriage_no=b.seat.carriage_no,
                    seat_no=b.seat.seat_no,
                    from_station_idx=b.start_seg,
                    to_station_idx=b.end_seg,
                    from_station_name=from_name,
                    to_station_name=to_name,
                    duration_min=b.duration_min,
                    departure_time=step_dep,
                    arrival_time=step_arr,
                    is_standing=b.is_standing,
                    compartment=comp_no,
                    seat_tags=list(b.seat.seat_tags),
                    passenger_index=p_idx,
                    group_seats=[] if b.is_standing else [b.seat.seat_no],
                    group_seat_uids=[] if b.is_standing else [b.seat.seat_uid],
                )
                all_steps.append(step_obj)
                p_plan_steps.append({
                    "carriage_no": b.seat.carriage_no,
                    "seat_no": b.seat.seat_no,
                    "seat_uid": b.seat.seat_uid,
                    "from_station_name": from_name,
                    "to_station_name": to_name,
                    "duration_min": b.duration_min,
                    "departure_time": step_dep,
                    "arrival_time": step_arr,
                    "is_standing": b.is_standing,
                })
                if not b.is_standing:
                    tickets_to_buy.append(
                        f"Osoba {p_idx}: {from_name} -> {to_name} (Wagon {b.seat.carriage_no}, Miejsce {b.seat.seat_no})"
                    )
                    purchase_instructions.append(
                        f"Osoba {p_idx}: {from_name} -> {to_name}: Wagon {b.seat.carriage_no}, Miejsce {b.seat.seat_no}"
                    )
                else:
                    purchase_instructions.append(
                        f"Osoba {p_idx}: {from_name} -> {to_name}: korytarz ({b.duration_min} min)"
                    )

            passenger_plans.append({
                "passenger_index": p_idx,
                "transfers_count": p_transfers,
                "standing_min": p_standing,
                "steps": p_plan_steps,
            })

        if len(passenger_plans) < passenger_count or not all_steps:
            break

        if first_person_primary_uid:
            banned_first_seats.add(first_person_primary_uid)

        if total_transfers == 0 and total_standing == 0:
            title = f"{_format_passengers_pl(passenger_count)} · bez przesiadek (indywidualnie)"
        elif total_standing == 0:
            title = f"{_format_passengers_pl(passenger_count)} · łącznie {format_transfers_pl(total_transfers)}"
        else:
            title = f"{_format_passengers_pl(passenger_count)} · {format_transfers_pl(total_transfers)}, korytarz {total_standing} min"

        strategies.append(
            OptimizationStrategy(
                rank=rank,
                title=title,
                total_score=round(total_score_acc / passenger_count, 2),
                transfers_count=total_transfers,
                total_standing_min=total_standing,
                carriages_used=carriages_used,
                steps=all_steps,
                tickets_to_buy=tickets_to_buy,
                purchase_instructions=purchase_instructions,
                passenger_count=passenger_count,
                group_mode="SPLIT_ALLOWED",
                group_summary=f"{_format_passengers_pl(passenger_count)} · najdłuższe fotele (można osobno)",
                passenger_plans=passenger_plans,
            )
        )

    return strategies


def solve_group_strategies(
    availability_matrix: Dict[str, List[int]],
    seats_meta: Dict[str, SeatMeta],
    station_names: List[str],
    segment_durations: List[int],
    config: Optional[OptimizerConfig] = None,
    top_k: int = 3,
    wagon_layouts: Optional[Dict[str, Any]] = None,
    passenger_count: int = 1,
    group_mode: str = "TOGETHER",
    carriage_order: Optional[List[int]] = None,
    departure_times: Optional[List[str]] = None,
    arrival_times: Optional[List[str]] = None,
) -> List[OptimizationStrategy]:
    """
    Unified entrypoint supporting 1..8 passengers:
      - passenger_count == 1: delegates directly to solve_top_strategies (unchanged single-passenger behavior).
      - passenger_count 2..8 + group_mode == 'TOGETHER': finds compact adjacent/same-compartment/same-carriage group blocks.
      - passenger_count 2..8 + group_mode == 'SPLIT_ALLOWED': finds longest-seat disjoint paths per passenger with proximity tie-breaker.
    """
    k = max(1, min(8, int(passenger_count or 1)))
    if k == 1:
        return solve_top_strategies(
            availability_matrix=availability_matrix,
            seats_meta=seats_meta,
            station_names=station_names,
            segment_durations=segment_durations,
            config=config,
            top_k=top_k,
            wagon_layouts=wagon_layouts,
            carriage_order=carriage_order,
            departure_times=departure_times,
            arrival_times=arrival_times,
        )

    cfg = config or OptimizerConfig()
    mode = "SPLIT_ALLOWED" if str(group_mode or "").strip().upper() == "SPLIT_ALLOWED" else "TOGETHER"
    if mode == "SPLIT_ALLOWED":
        return _solve_group_split_allowed(
            availability_matrix=availability_matrix,
            seats_meta=seats_meta,
            station_names=station_names,
            segment_durations=segment_durations,
            config=cfg,
            passenger_count=k,
            top_k=top_k,
            wagon_layouts=wagon_layouts,
            carriage_order=carriage_order,
            departure_times=departure_times,
            arrival_times=arrival_times,
        )
    return _solve_group_together(
        availability_matrix=availability_matrix,
        seats_meta=seats_meta,
        station_names=station_names,
        segment_durations=segment_durations,
        config=cfg,
        passenger_count=k,
        top_k=top_k,
        wagon_layouts=wagon_layouts,
        carriage_order=carriage_order,
        departure_times=departure_times,
        arrival_times=arrival_times,
    )
