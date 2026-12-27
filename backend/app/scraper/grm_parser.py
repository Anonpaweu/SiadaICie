"""
Pure parsers, filters, and URL builders for e-IC 2.0 GRM seatmap payloads and search URLs.

Extracted from ebilet_seat_scraper.py so unit tests, main API handlers, and the Playwright
scanner can share deterministic logic without coupling to Playwright internals.
"""
import re
import xml.etree.ElementTree as ET
from typing import Any, Dict, List, Optional, Tuple

import bs4

TARGET_CLASS = 2  # Hardcoded default: 2nd class sitting carriages

TAG_BIKE = "BIKE"
TAG_PREGNANT = "PREGNANT"
TAG_CHILD = "CHILD"
TAG_ELDERLY = "ELDERLY"
TAG_PRM_ASSIST = "PRM_ASSIST"
TAG_WHEELCHAIR = "WHEELCHAIR"
TAG_QUIET = "QUIET"
TAG_WINDOW = "WINDOW"
TAG_AISLE = "AISLE"
TAG_TABLE = "TABLE"

RESTRICTED_TAGS = {
    TAG_BIKE,
    TAG_PREGNANT,
    TAG_CHILD,
    TAG_ELDERLY,
    TAG_PRM_ASSIST,
    TAG_WHEELCHAIR,
}

TAG_LABELS_PL = {
    TAG_BIKE: "Rower",
    TAG_PREGNANT: "Kobieta w ciąży",
    TAG_CHILD: "Z dzieckiem",
    TAG_ELDERLY: "Senior",
    TAG_PRM_ASSIST: "Niepełnosprawność",
    TAG_WHEELCHAIR: "Osoba na wózku",
    TAG_QUIET: "Strefa ciszy",
    TAG_WINDOW: "Okno",
    TAG_AISLE: "Korytarz",
    TAG_TABLE: "Stolik",
}

PRM_WHEELCHAIR_MARKERS = (
    "na wózku",
    "na wozku",
    "wózku inwalidzkim",
    "wozku inwalidzkim",
    "opiekuna osoby na wózku",
    "opiekuna osoby na wozku",
    "wózek inwalidzki",
    "wozek inwalidzki",
)

SOLD_OUT_MARKERS = (
    "brak_miejsc",
    "brak miejsc",
    "brak wolnych miejsc",
    "brak dostępnych wagonów",
    "wyprzedan",
    "wyczerpano pulę miejsc",
)


def is_prm_wheelchair_label(aria_label: str) -> bool:
    """Returns True if an aria-label describes a wheelchair-only or wheelchair-companion PRM seat."""
    low = (aria_label or "").lower()
    return any(marker in low for marker in PRM_WHEELCHAIR_MARKERS)


def is_restricted_tag(tag: str) -> bool:
    return tag in RESTRICTED_TAGS


def format_seat_tag_pl(tag: str) -> str:
    return TAG_LABELS_PL.get(tag, tag)


def seat_priority_tier(tags: List[str]) -> int:
    """
    Hierarchy:
    0 = Normal / Quiet zone / comfort-only
    1 = Bike
    2 = Pregnant / Child / Elderly / PRM without wheelchair
    3 = Wheelchair
    """
    if TAG_WHEELCHAIR in tags:
        return 3
    if any(t in tags for t in (TAG_PREGNANT, TAG_CHILD, TAG_ELDERLY, TAG_PRM_ASSIST)):
        return 2
    if TAG_BIKE in tags:
        return 1
    return 0


def seat_tier_penalty(tags: List[str]) -> float:
    tier = seat_priority_tier(tags)
    if tier == 1:
        return 3.0
    if tier == 2:
        return 8.0
    if tier == 3:
        return 15.0
    return 0.0


def is_seat_allowed(tags: List[str], prefs: Any) -> bool:
    if prefs is None:
        allow_bike = False
        allow_pregnant = allow_child = allow_elderly = allow_prm_assist = allow_wheelchair = False
    else:
        allow_bike = bool(getattr(prefs, "allow_bike", False))
        allow_pregnant = bool(getattr(prefs, "allow_pregnant", False))
        allow_child = bool(getattr(prefs, "allow_child", False))
        allow_elderly = bool(getattr(prefs, "allow_elderly", False))
        allow_prm_assist = bool(getattr(prefs, "allow_prm_assist", False))
        allow_wheelchair = bool(getattr(prefs, "allow_wheelchair", False))

    if TAG_WHEELCHAIR in tags and not allow_wheelchair:
        return False
    if TAG_PREGNANT in tags and not allow_pregnant:
        return False
    if TAG_CHILD in tags and not allow_child:
        return False
    if TAG_ELDERLY in tags and not allow_elderly:
        return False
    if TAG_PRM_ASSIST in tags and not allow_prm_assist:
        return False
    if TAG_BIKE in tags and not allow_bike:
        return False
    return True


def is_sold_out_reason(reason: str) -> bool:
    """Distinguishes true sold-out errors from scrape/network/matching failures."""
    low = (reason or "").lower()
    return any(marker in low for marker in SOLD_OUT_MARKERS)


def parse_grm_wagon_svg_with_meta(
    svg_xml: str,
    ticket_class: int = TARGET_CLASS,
    include_wheelchair: bool = True,
) -> Tuple[List[str], Dict[str, List[str]]]:
    """
    Deterministically parses a GRM wagon SVG XML payload from /grm/wagon/svg/wbnet/...
    Returns (sorted_seats, {seat_no: [tags...]}), extracting attributes from aria-label,
    <eic:special>, and <title>.
    """
    if not svg_xml or not svg_xml.strip():
        return [], {}

    is_class1 = int(ticket_class) == 1
    seats: set[str] = set()
    seat_tags: Dict[str, List[str]] = {}

    def should_skip_class(aria_l: str, d_class_l: str) -> bool:
        if is_class1:
            return (
                "second class" in d_class_l
                or (("klasa 2" in aria_l or "kl. 2" in aria_l) and "klasa 1" not in aria_l and "kl. 1" not in aria_l)
            )
        return (
            "first class" in d_class_l
            or (("klasa 1" in aria_l or "kl. 1" in aria_l) and "klasa 2" not in aria_l and "kl. 2" not in aria_l)
        )

    def add_unique_tag(tag_list: List[str], tag: str) -> None:
        if tag not in tag_list:
            tag_list.append(tag)

    def extract_from_g_attrs(
        aria: str,
        d_class: str,
        text_num: str,
        extra_texts: List[str],
        icon_code: str,
        carriage_code: str,
    ) -> None:
        aria_l = (aria or "").lower()
        d_class_l = (d_class or "").lower()
        if "wolne" not in aria_l:
            return
        if "niedostepne" in aria_l or "niedostępne" in aria_l:
            return
        if should_skip_class(aria_l, d_class_l):
            return

        combined = " | ".join([aria_l] + [t.lower() for t in extra_texts if t])
        is_wheelchair = is_prm_wheelchair_label(combined) or icon_code in ("6", "S6") or carriage_code == "6"
        if is_wheelchair and not include_wheelchair:
            return

        num = (text_num or "").strip()
        if not num or not num.isdigit():
            m = re.search(r"miejsce\s+(\d+)", aria, re.IGNORECASE)
            if m:
                num = m.group(1)
        if num and num.isdigit():
            seats.add(num)
            tags = seat_tags.setdefault(num, [])
            if is_wheelchair:
                add_unique_tag(tags, TAG_WHEELCHAIR)
            elif any(k in combined for k in ("niepełnosprawn", "niepelnosprawn", "ograniczon")):
                add_unique_tag(tags, TAG_PRM_ASSIST)
            if "rower" in combined or icon_code == "S1" or carriage_code == "24":
                add_unique_tag(tags, TAG_BIKE)
            if any(k in combined for k in ("w ciąży", "w ciazy", "ciężarn", "ciezarn")):
                add_unique_tag(tags, TAG_PREGNANT)
            if any(k in combined for k in ("z dzieckiem", "matk", "rodzin")):
                add_unique_tag(tags, TAG_CHILD)
            if any(k in combined for k in ("starsz", "senior")):
                add_unique_tag(tags, TAG_ELDERLY)
            if "strefa ciszy" in combined or "ciszy" in combined:
                add_unique_tag(tags, TAG_QUIET)
            if "okno" in combined:
                add_unique_tag(tags, TAG_WINDOW)
            if "korytarz" in combined:
                add_unique_tag(tags, TAG_AISLE)
            if "stolik" in combined:
                add_unique_tag(tags, TAG_TABLE)

    parsed_via_xml = False
    try:
        cleaned = svg_xml.strip()
        if "<svg" in cleaned and not cleaned.startswith("<svg") and not cleaned.startswith("<?xml"):
            svg_start = cleaned.find("<svg")
            svg_end = cleaned.rfind("</svg>")
            if svg_start != -1 and svg_end != -1:
                cleaned = cleaned[svg_start : svg_end + len("</svg>")]

        root = ET.fromstring(cleaned)
        parsed_via_xml = True
        for elem in root.iter():
            tag = elem.tag.split("}", 1)[-1].lower() if isinstance(elem.tag, str) else ""
            if tag != "g":
                continue
            aria = elem.attrib.get("aria-label", "")
            d_class = elem.attrib.get("data-class", "")
            text_num = ""
            extra_texts: List[str] = []
            icon_code = ""
            carriage_code = ""
            for child in elem.iter():
                c_tag = child.tag.split("}", 1)[-1].lower() if isinstance(child.tag, str) else ""
                if c_tag == "text" and child.text and not text_num:
                    text_num = child.text.strip()
                elif c_tag == "special":
                    for k, v in child.attrib.items():
                        kl = k.lower()
                        if kl in ("pl", "en") and v:
                            extra_texts.append(v.strip())
                        elif kl == "iconcode" and v and not icon_code:
                            icon_code = v.strip().upper()
                        elif kl == "carriagecode" and v and not carriage_code:
                            carriage_code = v.strip()
                    if child.text and child.text.strip():
                        extra_texts.append(child.text.strip())
                elif c_tag == "title" and child.text and child.text.strip():
                    extra_texts.append(child.text.strip())
            extract_from_g_attrs(aria, d_class, text_num, extra_texts, icon_code, carriage_code)
    except ET.ParseError:
        parsed_via_xml = False

    if not parsed_via_xml:
        soup = bs4.BeautifulSoup(svg_xml, "html.parser")
        for g in soup.find_all("g"):
            aria = str(g.get("aria-label") or "")
            d_class = str(g.get("data-class") or "")
            t_el = g.find("text")
            text_num = t_el.get_text(strip=True) if t_el else ""
            extra_texts = []
            icon_code = ""
            carriage_code = ""
            for sp in g.find_all(lambda el: getattr(el, "name", "") and el.name.lower().endswith("special")):
                for attr_name in ("pl", "en"):
                    if sp.get(attr_name):
                        extra_texts.append(str(sp.get(attr_name)).strip())
                if sp.get("iconcode") and not icon_code:
                    icon_code = str(sp.get("iconcode")).strip().upper()
                if sp.get("carriagecode") and not carriage_code:
                    carriage_code = str(sp.get("carriagecode")).strip()
                if sp.get_text(strip=True):
                    extra_texts.append(sp.get_text(strip=True))
            for ttl in g.find_all("title"):
                if ttl.get_text(strip=True):
                    extra_texts.append(ttl.get_text(strip=True))
            extract_from_g_attrs(aria, d_class, text_num, extra_texts, icon_code, carriage_code)

    sorted_seats = sorted(seats, key=lambda x: int(x))
    filtered_tags = {s: seat_tags[s] for s in sorted_seats if seat_tags.get(s)}
    return sorted_seats, filtered_tags


def parse_grm_wagon_svg(svg_xml: str, ticket_class: int = TARGET_CLASS) -> List[str]:
    """
    Deterministically parses a GRM wagon SVG XML payload from /grm/wagon/svg/wbnet/...
    Extracts free seat numbers matching ticket_class (1 or 2) and excludes wheelchair-only PRM seats.
    """
    seats, _ = parse_grm_wagon_svg_with_meta(svg_xml, ticket_class=ticket_class, include_wheelchair=False)
    return seats


_TRANSFORM_TRANSLATE_RE = re.compile(
    r"translate\(\s*(-?\d+(?:\.\d+)?)(?:[\s,]+(-?\d+(?:\.\d+)?))?\s*\)",
    re.IGNORECASE,
)
_TRANSFORM_MATRIX_RE = re.compile(
    r"matrix\(\s*(-?\d+(?:\.\d+)?)[\s,]+(-?\d+(?:\.\d+)?)[\s,]+(-?\d+(?:\.\d+)?)[\s,]+"
    r"(-?\d+(?:\.\d+)?)[\s,]+(-?\d+(?:\.\d+)?)[\s,]+(-?\d+(?:\.\d+)?)\s*\)",
    re.IGNORECASE,
)
_PATH_MOVE_RE = re.compile(r"[Mm]\s*(-?\d+(?:\.\d+)?)[\s,]+(-?\d+(?:\.\d+)?)")


def _safe_float(val: Any) -> Optional[float]:
    if val is None:
        return None
    s = str(val).strip().replace("px", "").replace(",", ".")
    if not s:
        return None
    try:
        return float(s)
    except ValueError:
        return None


def _parse_transform_offset(transform: str) -> Tuple[float, float]:
    if not transform:
        return 0.0, 0.0
    tx, ty = 0.0, 0.0
    for m in _TRANSFORM_TRANSLATE_RE.finditer(transform):
        tx += float(m.group(1))
        if m.group(2) is not None:
            ty += float(m.group(2))
    for m in _TRANSFORM_MATRIX_RE.finditer(transform):
        tx += float(m.group(5))
        ty += float(m.group(6))
    return tx, ty


def _seat_compartment_from_no(seat_no: str) -> Optional[int]:
    if not seat_no or not seat_no.isdigit():
        return None
    n = int(seat_no)
    return n // 10 if n >= 10 else 1


def _pkp_compartment_neighbors(seat_no: str, compartment_seats: List[str]) -> List[str]:
    """
    Deterministic fallback neighbor mapping for standard PKP UIC 580 6/8-seat compartments when SVG coords are missing.
    Standard UIC 580 6-seat compartment: window (5,6), middle (3,4), aisle (1,2).
    In 8-seat compartments, seats 7 and 8 sit adjacent to middle seats 3 and 4.
    """
    if not seat_no.isdigit():
        return []
    comp_set = set(compartment_seats)
    unit = int(seat_no) % 10
    base = (int(seat_no) // 10) * 10
    pair_map = {
        5: [3],
        6: [4],
        3: [5, 1],
        4: [6, 2],
        1: [3],
        2: [4],
        7: [3],
        8: [4],
    }
    candidates = [str(base + u) for u in pair_map.get(unit, []) if str(base + u) in comp_set and str(base + u) != seat_no]
    if candidates:
        return candidates[:2]
    # Generic fallback: numerically closest seat in the same compartment
    others = [s for s in compartment_seats if s != seat_no and s.isdigit()]
    if not others:
        return []
    others.sort(key=lambda s: abs(int(s) - int(seat_no)))
    return others[:1]


def _compute_geometric_neighbors(
    seats_data: List[Dict[str, Any]],
    layout_type: str,
) -> None:
    """
    Populates `neighbors` (list of adjacent seat_no strings) in-place for each seat entry.
    Uses extracted (x, y) geometry when available, with deterministic PKP compartment fallback.
    """
    if not seats_data:
        return

    coords_valid = any(
        abs(s["x"] - seats_data[0]["x"]) > 1e-3 or abs(s["y"] - seats_data[0]["y"]) > 1e-3
        for s in seats_data[1:]
    )

    by_comp: Dict[Optional[int], List[str]] = {}
    for s in seats_data:
        by_comp.setdefault(s.get("compartment"), []).append(s["seat_no"])

    if not coords_valid:
        for s in seats_data:
            s["neighbors"] = _pkp_compartment_neighbors(s["seat_no"], by_comp.get(s.get("compartment"), []))
        return

    # Compute characteristic nearest-neighbor distance d_min across the wagon
    nn_dists: List[float] = []
    for i, a in enumerate(seats_data):
        best = float("inf")
        for j, b in enumerate(seats_data):
            if i == j:
                continue
            d = ((a["x"] - b["x"]) ** 2 + (a["y"] - b["y"]) ** 2) ** 0.5
            if d > 1e-3 and d < best:
                best = d
        if best < float("inf"):
            nn_dists.append(best)

    if not nn_dists:
        for s in seats_data:
            s["neighbors"] = []
        return

    nn_dists.sort()
    d_min = nn_dists[len(nn_dists) // 2]
    max_adj_dist = d_min * 1.55

    for i, a in enumerate(seats_data):
        candidates: List[Tuple[float, str]] = []
        for j, b in enumerate(seats_data):
            if i == j:
                continue
            dx = abs(a["x"] - b["x"])
            dy = abs(a["y"] - b["y"])
            dist = (dx * dx + dy * dy) ** 0.5
            if dist > max_adj_dist or dist <= 1e-3:
                continue
            if layout_type == "compartment":
                # Stay strictly inside the same compartment and same bench (side-by-side along short axis)
                if a.get("compartment") is not None and a.get("compartment") != b.get("compartment"):
                    continue
                if dx <= d_min * 0.55 and dy <= max_adj_dist:
                    candidates.append((dist, b["seat_no"]))
            else:
                # Open-saloon: prefer immediate side-by-side seat (small dx, ~d_min dy) without crossing the aisle
                if dx <= d_min * 0.55 and dy <= max_adj_dist:
                    candidates.append((dist, b["seat_no"]))

        candidates.sort(key=lambda item: (item[0], int(item[1]) if item[1].isdigit() else 999))
        a["neighbors"] = [seat_no for _, seat_no in candidates[:2]]


def _extract_tags_from_combined(combined: str, icon_code: str, carriage_code: str) -> List[str]:
    tags: List[str] = []

    def add_u(t: str) -> None:
        if t not in tags:
            tags.append(t)

    is_wheelchair = is_prm_wheelchair_label(combined) or icon_code in ("6", "S6") or carriage_code == "6"
    if is_wheelchair:
        add_u(TAG_WHEELCHAIR)
    elif any(k in combined for k in ("niepełnosprawn", "niepelnosprawn", "ograniczon")):
        add_u(TAG_PRM_ASSIST)
    if "rower" in combined or icon_code == "S1" or carriage_code == "24":
        add_u(TAG_BIKE)
    if any(k in combined for k in ("w ciąży", "w ciazy", "ciężarn", "ciezarn")):
        add_u(TAG_PREGNANT)
    if any(k in combined for k in ("z dzieckiem", "matk", "rodzin")):
        add_u(TAG_CHILD)
    if any(k in combined for k in ("starsz", "senior")):
        add_u(TAG_ELDERLY)
    if "strefa ciszy" in combined or "ciszy" in combined:
        add_u(TAG_QUIET)
    if "okno" in combined:
        add_u(TAG_WINDOW)
    if "korytarz" in combined:
        add_u(TAG_AISLE)
    if "stolik" in combined:
        add_u(TAG_TABLE)
    return tags


def parse_grm_wagon_layout(
    svg_xml: str,
    ticket_class: int = TARGET_CLASS,
    carriage_no: Optional[int] = None,
) -> Optional[Dict[str, Any]]:
    """
    Extracts full spatial geometry (ALL seats in target class: both free and occupied)
    from a GRM wagon SVG XML payload without copying raw PKP artwork.
    Returns:
      {
        "carriage_no": int | None,
        "source": "grm_svg",
        "layout_type": "compartment" | "open",
        "view_box": {"min_x": float, "min_y": float, "width": float, "height": float},
        "seats": [
          {
            "seat_no": str,
            "x": float,
            "y": float,
            "compartment": int | None,
            "tags": List[str],
            "neighbors": List[str],
          },
          ...
        ],
      }
    """
    if not svg_xml or not svg_xml.strip():
        return None

    is_class1 = int(ticket_class) == 1

    def should_skip_class(aria_l: str, d_class_l: str) -> bool:
        if is_class1:
            return (
                "second class" in d_class_l
                or (("klasa 2" in aria_l or "kl. 2" in aria_l) and "klasa 1" not in aria_l and "kl. 1" not in aria_l)
            )
        return (
            "first class" in d_class_l
            or (("klasa 1" in aria_l or "kl. 1" in aria_l) and "klasa 2" not in aria_l and "kl. 2" not in aria_l)
        )

    seats_by_no: Dict[str, Dict[str, Any]] = {}
    vb_min_x, vb_min_y, vb_w, vb_h = 0.0, 0.0, 0.0, 0.0

    def _parse_viewbox(vb_str: str, w_attr: Any, h_attr: Any) -> Tuple[float, float, float, float]:
        if vb_str:
            parts = [p for p in re.split(r"[\s,]+", vb_str.strip()) if p]
            if len(parts) == 4:
                vals = [_safe_float(p) for p in parts]
                if all(v is not None for v in vals):
                    return float(vals[0]), float(vals[1]), float(vals[2]), float(vals[3])  # type: ignore[arg-type]
        wf = _safe_float(w_attr) or 0.0
        hf = _safe_float(h_attr) or 0.0
        return 0.0, 0.0, wf, hf

    def _register_seat(
        aria: str,
        d_class: str,
        text_num: str,
        extra_texts: List[str],
        icon_code: str,
        carriage_code: str,
        xy: Optional[Tuple[float, float]],
    ) -> None:
        aria_l = (aria or "").lower()
        d_class_l = (d_class or "").lower()
        if should_skip_class(aria_l, d_class_l):
            return

        # Must look like a seat element (aria-label mentions miejsce/seat/wolne/zajęte or data-class present)
        has_seat_marker = any(
            k in aria_l for k in ("miejsce", "wolne", "zajęte", "zajete", "niedostępne", "niedostepne", "seat")
        ) or bool(d_class_l)
        if not has_seat_marker:
            return

        num = (text_num or "").strip()
        if not num or not num.isdigit():
            m = re.search(r"miejsce\s+(\d+)", aria, re.IGNORECASE)
            if m:
                num = m.group(1)
        if not num or not num.isdigit():
            return

        combined = " | ".join([aria_l] + [t.lower() for t in extra_texts if t])
        tags = _extract_tags_from_combined(combined, icon_code, carriage_code)
        x_val = round(xy[0], 2) if xy else 0.0
        y_val = round(xy[1], 2) if xy else 0.0

        existing = seats_by_no.get(num)
        if existing is None:
            seats_by_no[num] = {
                "seat_no": num,
                "x": x_val,
                "y": y_val,
                "compartment": _seat_compartment_from_no(num),
                "tags": tags,
                "neighbors": [],
            }
        else:
            for t in tags:
                if t not in existing["tags"]:
                    existing["tags"].append(t)
            if existing["x"] == 0.0 and existing["y"] == 0.0 and xy is not None:
                existing["x"] = x_val
                existing["y"] = y_val

    def _extract_xy_from_xml_elem(elem: ET.Element, parent_tx: float, parent_ty: float) -> Optional[Tuple[float, float]]:
        gx, gy = _parse_transform_offset(elem.attrib.get("transform", ""))
        tx, ty = parent_tx + gx, parent_ty + gy

        # 1. Prefer <rect> or <image> center
        for child in elem.iter():
            c_tag = child.tag.split("}", 1)[-1].lower() if isinstance(child.tag, str) else ""
            if c_tag in ("rect", "image"):
                cx = _safe_float(child.attrib.get("x"))
                cy = _safe_float(child.attrib.get("y"))
                cw = _safe_float(child.attrib.get("width")) or 0.0
                ch = _safe_float(child.attrib.get("height")) or 0.0
                if cx is not None and cy is not None:
                    ctx, cty = _parse_transform_offset(child.attrib.get("transform", ""))
                    return (tx + ctx + cx + cw / 2.0, ty + cty + cy + ch / 2.0)
            elif c_tag == "circle":
                cx = _safe_float(child.attrib.get("cx"))
                cy = _safe_float(child.attrib.get("cy"))
                if cx is not None and cy is not None:
                    return (tx + cx, ty + cy)

        # 2. Fallback to <text x y>
        for child in elem.iter():
            c_tag = child.tag.split("}", 1)[-1].lower() if isinstance(child.tag, str) else ""
            if c_tag == "text":
                cx = _safe_float(child.attrib.get("x"))
                cy = _safe_float(child.attrib.get("y"))
                if cx is not None and cy is not None:
                    ctx, cty = _parse_transform_offset(child.attrib.get("transform", ""))
                    return (tx + ctx + cx, ty + cty + cy)

        # 3. Fallback to first Move command in <path d="M x y ...">
        for child in elem.iter():
            c_tag = child.tag.split("}", 1)[-1].lower() if isinstance(child.tag, str) else ""
            if c_tag == "path":
                d_attr = child.attrib.get("d", "")
                m = _PATH_MOVE_RE.search(d_attr)
                if m:
                    return (tx + float(m.group(1)), ty + float(m.group(2)))

        if gx != 0.0 or gy != 0.0 or parent_tx != 0.0 or parent_ty != 0.0:
            return (tx, ty)
        return None

    parsed_via_xml = False
    try:
        cleaned = svg_xml.strip()
        if "<svg" in cleaned and not cleaned.startswith("<svg") and not cleaned.startswith("<?xml"):
            svg_start = cleaned.find("<svg")
            svg_end = cleaned.rfind("</svg>")
            if svg_start != -1 and svg_end != -1:
                cleaned = cleaned[svg_start : svg_end + len("</svg>")]

        root = ET.fromstring(cleaned)
        parsed_via_xml = True
        vb_min_x, vb_min_y, vb_w, vb_h = _parse_viewbox(
            root.attrib.get("viewBox") or root.attrib.get("viewbox") or "",
            root.attrib.get("width"),
            root.attrib.get("height"),
        )

        def _walk(node: ET.Element, acc_tx: float, acc_ty: float) -> None:
            tag = node.tag.split("}", 1)[-1].lower() if isinstance(node.tag, str) else ""
            ntx, nty = _parse_transform_offset(node.attrib.get("transform", ""))
            if tag == "g":
                aria = node.attrib.get("aria-label", "")
                d_class = node.attrib.get("data-class", "")
                if aria or d_class:
                    text_num = ""
                    extra_texts: List[str] = []
                    icon_code = ""
                    carriage_code = ""
                    for child in node.iter():
                        c_tag = child.tag.split("}", 1)[-1].lower() if isinstance(child.tag, str) else ""
                        if c_tag == "text" and child.text and not text_num:
                            text_num = child.text.strip()
                        elif c_tag == "special":
                            for k, v in child.attrib.items():
                                kl = k.lower()
                                if kl in ("pl", "en") and v:
                                    extra_texts.append(v.strip())
                                elif kl == "iconcode" and v and not icon_code:
                                    icon_code = v.strip().upper()
                                elif kl == "carriagecode" and v and not carriage_code:
                                    carriage_code = v.strip()
                            if child.text and child.text.strip():
                                extra_texts.append(child.text.strip())
                        elif c_tag == "title" and child.text and child.text.strip():
                            extra_texts.append(child.text.strip())
                    xy = _extract_xy_from_xml_elem(node, acc_tx, acc_ty)
                    _register_seat(aria, d_class, text_num, extra_texts, icon_code, carriage_code, xy)
            for child in node:
                _walk(child, acc_tx + ntx, acc_ty + nty)

        _walk(root, 0.0, 0.0)
    except ET.ParseError:
        parsed_via_xml = False

    if not parsed_via_xml:
        soup = bs4.BeautifulSoup(svg_xml, "html.parser")
        svg_el = soup.find("svg")
        if svg_el:
            vb_min_x, vb_min_y, vb_w, vb_h = _parse_viewbox(
                str(svg_el.get("viewBox") or svg_el.get("viewbox") or ""),
                svg_el.get("width"),
                svg_el.get("height"),
            )
        for g in soup.find_all("g"):
            aria = str(g.get("aria-label") or "")
            d_class = str(g.get("data-class") or "")
            if not aria and not d_class:
                continue
            t_el = g.find("text")
            text_num = t_el.get_text(strip=True) if t_el else ""
            extra_texts = []
            icon_code = ""
            carriage_code = ""
            for sp in g.find_all(lambda el: getattr(el, "name", "") and el.name.lower().endswith("special")):
                for attr_name in ("pl", "en"):
                    if sp.get(attr_name):
                        extra_texts.append(str(sp.get(attr_name)).strip())
                if sp.get("iconcode") and not icon_code:
                    icon_code = str(sp.get("iconcode")).strip().upper()
                if sp.get("carriagecode") and not carriage_code:
                    carriage_code = str(sp.get("carriagecode")).strip()
                if sp.get_text(strip=True):
                    extra_texts.append(sp.get_text(strip=True))
            for ttl in g.find_all("title"):
                if ttl.get_text(strip=True):
                    extra_texts.append(ttl.get_text(strip=True))

            gx, gy = _parse_transform_offset(str(g.get("transform") or ""))
            xy: Optional[Tuple[float, float]] = None
            rect_el = g.find("rect") or g.find("image")
            if rect_el and _safe_float(rect_el.get("x")) is not None and _safe_float(rect_el.get("y")) is not None:
                rx = float(_safe_float(rect_el.get("x")) or 0.0)
                ry = float(_safe_float(rect_el.get("y")) or 0.0)
                rw = float(_safe_float(rect_el.get("width")) or 0.0)
                rh = float(_safe_float(rect_el.get("height")) or 0.0)
                xy = (gx + rx + rw / 2.0, gy + ry + rh / 2.0)
            elif t_el and _safe_float(t_el.get("x")) is not None and _safe_float(t_el.get("y")) is not None:
                xy = (gx + float(_safe_float(t_el.get("x")) or 0.0), gy + float(_safe_float(t_el.get("y")) or 0.0))
            elif gx != 0.0 or gy != 0.0:
                xy = (gx, gy)
            _register_seat(aria, d_class, text_num, extra_texts, icon_code, carriage_code, xy)

    if not seats_by_no:
        return None

    sorted_seats = [seats_by_no[k] for k in sorted(seats_by_no.keys(), key=lambda x: int(x))]
    return _finalize_grm_layout(sorted_seats, carriage_no, vb_min_x, vb_min_y, vb_w, vb_h)


def _analyze_wagon_geometry(
    sorted_seats: List[Dict[str, Any]],
    vb_min_y: float,
    vb_h: float,
) -> Tuple[str, Dict[str, Any], List[Dict[str, float]]]:
    """
    Deterministically classifies a wagon as 'open' (central aisle) vs 'compartment' (side corridor)
    directly from extracted (x, y) seat geometry and seat window/table tags, and detects table positions.
    """
    if not sorted_seats:
        return "compartment", {"position": "bottom"}, []

    # Check if coordinates are meaningfully spread
    ys = [s["y"] for s in sorted_seats]
    xs = [s["x"] for s in sorted_seats]
    coords_valid = (max(ys) - min(ys) > 1.0) or (max(xs) - min(xs) > 1.0)

    units_9_0 = sum(1 for s in sorted_seats if int(s["seat_no"]) % 10 in (0, 9))
    has_table = any(TAG_TABLE in s["tags"] for s in sorted_seats)

    if not coords_valid:
        l_type = "open" if (units_9_0 >= 2 or has_table) else "compartment"
        corridor = {"position": "middle"} if l_type == "open" else {"position": "bottom"}
        return l_type, corridor, []

    # Estimate characteristic nearest-neighbor seat spacing d_min (robust against 1-4px SVG rounding jitter)
    nn_dists: List[float] = []
    for i, a in enumerate(sorted_seats):
        best = float("inf")
        for j, b in enumerate(sorted_seats):
            if i == j:
                continue
            d = ((a["x"] - b["x"]) ** 2 + (a["y"] - b["y"]) ** 2) ** 0.5
            if d > 5.0 and d < best:
                best = d
        if best < float("inf"):
            nn_dists.append(best)
    nn_dists.sort()
    d_min = nn_dists[len(nn_dists) // 2] if nn_dists else 32.0
    row_tol = max(10.0, d_min * 0.42)

    sorted_ys = sorted(ys)
    y_clusters: List[List[float]] = []
    for y_val in sorted_ys:
        if not y_clusters or abs(y_val - (sum(y_clusters[-1]) / len(y_clusters[-1]))) > row_tol:
            y_clusters.append([y_val])
        else:
            y_clusters[-1].append(y_val)

    y_levels = [round(sum(c) / len(c), 2) for c in y_clusters]
    gaps = [round(y_levels[i + 1] - y_levels[i], 2) for i in range(len(y_levels) - 1)]

    # Check if WINDOW seats exist on BOTH top and bottom edges (definitive proof of open-saloon car!)
    top_y = y_levels[0]
    bot_y = y_levels[-1]
    top_has_window = any(abs(s["y"] - top_y) <= row_tol and TAG_WINDOW in s["tags"] for s in sorted_seats)
    bot_has_window = any(abs(s["y"] - bot_y) <= row_tol and TAG_WINDOW in s["tags"] for s in sorted_seats)
    windows_both_sides = top_has_window and bot_has_window and len(y_levels) >= 3

    # Check for a central aisle gap between seat rows
    middle_aisle_idx: Optional[int] = None
    if len(gaps) >= 2:
        min_gap = min(g for g in gaps if g > 0.1) if any(g > 0.1 for g in gaps) else 1.0
        max_gap = max(gaps)
        max_idx = gaps.index(max_gap)
        if max_gap >= min_gap * 1.32:
            middle_aisle_idx = max_idx

    is_open = (middle_aisle_idx is not None) or windows_both_sides or (units_9_0 >= 2) or has_table

    if is_open:
        if middle_aisle_idx is not None:
            corridor: Dict[str, Any] = {
                "position": "middle",
                "y1": y_levels[middle_aisle_idx],
                "y2": y_levels[middle_aisle_idx + 1],
            }
        elif len(y_levels) >= 2:
            mid_i = (len(y_levels) - 1) // 2
            corridor = {
                "position": "middle",
                "y1": y_levels[mid_i],
                "y2": y_levels[mid_i + 1],
            }
        else:
            corridor = {"position": "middle"}
        layout_type = "open"
    else:
        layout_type = "compartment"
        # Detect whether side corridor sits at bottom or top of viewBox
        space_top = (min(ys) - vb_min_y) if vb_h > 0 else 0.0
        space_bottom = ((vb_min_y + vb_h) - max(ys)) if vb_h > 0 else 1.0
        corridor = {"position": "top" if space_top > space_bottom * 1.25 else "bottom"}

    # Detect table midpoints between facing seats that both carry TAG_TABLE
    tables: List[Dict[str, float]] = []
    table_seats = [s for s in sorted_seats if TAG_TABLE in s["tags"]]
    if len(table_seats) >= 2:
        used_pairs = set()
        for i, a in enumerate(table_seats):
            best_j = None
            best_dx = float("inf")
            for j, b in enumerate(table_seats):
                if i == j:
                    continue
                if abs(a["y"] - b["y"]) > row_tol:
                    continue
                dx = abs(a["x"] - b["x"])
                if 10.0 < dx < best_dx and dx < 180.0:
                    best_dx = dx
                    best_j = j
            if best_j is not None:
                pair_key = (min(i, best_j), max(i, best_j))
                if pair_key not in used_pairs:
                    used_pairs.add(pair_key)
                    b = table_seats[best_j]
                    tables.append({
                        "x": round((a["x"] + b["x"]) / 2.0, 2),
                        "y": round((a["y"] + b["y"]) / 2.0, 2),
                    })

    return layout_type, corridor, tables


    # (helper ends here)


def _finalize_grm_layout(
    sorted_seats: List[Dict[str, Any]],
    carriage_no: Optional[int],
    vb_min_x: float,
    vb_min_y: float,
    vb_w: float,
    vb_h: float,
) -> Dict[str, Any]:
    layout_type, corridor, tables = _analyze_wagon_geometry(sorted_seats, vb_min_y, vb_h)
    _compute_geometric_neighbors(sorted_seats, layout_type)

    xs = [s["x"] for s in sorted_seats]
    ys = [s["y"] for s in sorted_seats]
    if vb_w <= 0.0 or vb_h <= 0.0:
        min_x = min(xs) - 24.0
        min_y = min(ys) - 24.0
        max_x = max(xs) + 24.0
        max_y = max(ys) + 24.0
        vb_min_x, vb_min_y = round(min_x, 2), round(min_y, 2)
        vb_w = round(max(120.0, max_x - min_x), 2)
        vb_h = round(max(80.0, max_y - min_y), 2)

    return {
        "carriage_no": carriage_no,
        "source": "grm_svg",
        "layout_type": layout_type,
        "corridor": corridor,
        "tables": tables,
        "view_box": {
            "min_x": vb_min_x,
            "min_y": vb_min_y,
            "width": vb_w,
            "height": vb_h,
        },
        "seats": sorted_seats,
    }


def synthesize_fallback_wagon_layout(
    carriage_no: int,
    seat_numbers: List[str],
    seat_tags_by_no: Optional[Dict[str, List[str]]] = None,
) -> Dict[str, Any]:
    """
    Synthesizes a clean horizontal PKP compartment layout from available seat numbers
    when raw GRM SVG geometry was not scraped (e.g., Offline Text Editor or mock scenarios).
    """
    tags_map = seat_tags_by_no or {}
    numeric_seats = sorted({s for s in seat_numbers if str(s).isdigit()}, key=lambda x: int(x))
    comp_map: Dict[int, List[str]] = {}
    for s in numeric_seats:
        comp = _seat_compartment_from_no(s) or 1
        comp_map.setdefault(comp, []).append(s)

    # Standard UIC 580 6-seat compartment slots inside each compartment block:
    # Top row (window): x5, x6; Middle row: x3, x4; Bottom row (aisle): x1, x2
    # If compartment has 7/8, add a 4th row.
    comp_ids = sorted(comp_map.keys())
    seats_out: List[Dict[str, Any]] = []
    comp_w = 112.0
    comp_gap = 14.0
    pad_x = 28.0
    pad_y = 26.0
    row_h = 36.0

    for idx, comp_id in enumerate(comp_ids):
        existing_units = {int(s) % 10 for s in comp_map[comp_id]}
        max_slots = [5, 6, 3, 4, 1, 2]
        if 7 in existing_units or 8 in existing_units:
            max_slots.extend([7, 8])
        # Build full compartment seats (both free and occupied placeholders) for realistic spatial context
        base = comp_id * 10 if comp_id >= 1 and any(int(s) >= 10 for s in comp_map[comp_id]) else 0
        comp_all_nos: List[str] = []
        if base > 0:
            for u in max_slots:
                comp_all_nos.append(str(base + u))
            for s in comp_map[comp_id]:
                if s not in comp_all_nos:
                    comp_all_nos.append(s)
        else:
            comp_all_nos = list(comp_map[comp_id])

        origin_x = pad_x + idx * (comp_w + comp_gap)
        slot_pos = {
            5: (origin_x + 28.0, pad_y + 0 * row_h),
            6: (origin_x + 84.0, pad_y + 0 * row_h),
            3: (origin_x + 28.0, pad_y + 1 * row_h),
            4: (origin_x + 84.0, pad_y + 1 * row_h),
            1: (origin_x + 28.0, pad_y + 2 * row_h),
            2: (origin_x + 84.0, pad_y + 2 * row_h),
            7: (origin_x + 28.0, pad_y + 3 * row_h),
            8: (origin_x + 84.0, pad_y + 3 * row_h),
        }

        for s_idx, s_no in enumerate(comp_all_nos):
            u = int(s_no) % 10
            if u in slot_pos:
                sx, sy = slot_pos[u]
            else:
                sx = origin_x + (28.0 if s_idx % 2 == 0 else 84.0)
                sy = pad_y + (s_idx // 2) * row_h
            s_tags = list(tags_map.get(s_no, []))
            if u in (5, 6) and TAG_WINDOW not in s_tags:
                s_tags.append(TAG_WINDOW)
            elif u in (1, 2) and TAG_AISLE not in s_tags:
                s_tags.append(TAG_AISLE)
            seats_out.append(
                {
                    "seat_no": s_no,
                    "x": round(sx, 2),
                    "y": round(sy, 2),
                    "compartment": comp_id,
                    "tags": s_tags,
                    "neighbors": _pkp_compartment_neighbors(s_no, comp_all_nos),
                }
            )

    total_w = pad_x * 2 + max(1, len(comp_ids)) * comp_w + max(0, len(comp_ids) - 1) * comp_gap
    has_4_rows = any((int(s["seat_no"]) % 10) in (7, 8) for s in seats_out)
    total_h = pad_y * 2 + (4 if has_4_rows else 3) * row_h + 24.0  # extra 24px for bottom corridor strip

    return {
        "carriage_no": carriage_no,
        "source": "synthesized",
        "layout_type": "compartment",
        "corridor": {"position": "bottom"},
        "tables": [],
        "view_box": {
            "min_x": 0.0,
            "min_y": 0.0,
            "width": round(total_w, 2),
            "height": round(total_h, 2),
        },
        "seats": seats_out,
    }


def extract_sklad_composition(
    sklad_data: Dict[str, Any],
) -> Tuple[List[int], List[int], Optional[int]]:
    """
    Deterministically extracts full train composition metadata from /grm/sklad/wbnet/ JSON:
      - carriage_order: ordered list of ALL numeric wagon numbers (both classes + WARS/service cars)
      - unavailable_carriages: numeric wagon numbers listed in wagonyNiedostepne
      - wars_carriage_no: detected restaurant/WARS wagon number, if present
    """
    if not isinstance(sklad_data, dict):
        return [], [], None

    carriage_order: List[int] = []
    seen_order: set[int] = set()

    def _add_car(raw_val: Any) -> Optional[int]:
        s = str(raw_val or "").strip()
        if s.isdigit():
            val = int(s)
            if val > 0 and val not in seen_order:
                seen_order.add(val)
                carriage_order.append(val)
            return val if val > 0 else None
        return None

    wars_carriage_no: Optional[int] = None
    wars_markers = ("WR", "WARS", "RESTAUR", "GASTRONOM", "BISTRO", "BAR")

    raw_wagony = sklad_data.get("wagony")
    if isinstance(raw_wagony, list):
        for w in raw_wagony:
            if isinstance(w, dict):
                w_no_raw = w.get("nr", w.get("number", w.get("nrWagonu", w.get("numer", ""))))
                c_int = _add_car(w_no_raw)
                if c_int is not None and wars_carriage_no is None:
                    meta_blob = " ".join(
                        str(w.get(k, "") or "")
                        for k in ("typ", "type", "rodzaj", "nazwa", "klasa", "opis")
                    ).upper()
                    if any(m in meta_blob for m in wars_markers) or bool(w.get("czyGastronomiczny") or w.get("wars")):
                        wars_carriage_no = c_int
            else:
                _add_car(w)

    # Supplement from wagonySchemat (preserves JSON key order), klasa1, klasa2, wagonyNiedostepne
    raw_schemat = sklad_data.get("wagonySchemat")
    if isinstance(raw_schemat, dict):
        for k, v in raw_schemat.items():
            c_int = _add_car(k)
            if c_int is not None and wars_carriage_no is None:
                if any(m in str(v or "").upper() for m in wars_markers):
                    wars_carriage_no = c_int

    for key in ("klasa1", "klasa2", "wagonyNiedostepne"):
        raw_list = sklad_data.get(key)
        if isinstance(raw_list, list):
            for w in raw_list:
                _add_car(w)

    # Check wagonyUdogodnienia for dining/WARS amenity code "312" (verified live on grm-bb) or text markers
    if wars_carriage_no is None:
        raw_udog = sklad_data.get("wagonyUdogodnienia")
        if isinstance(raw_udog, dict):
            for k, v in raw_udog.items():
                if not str(k).strip().isdigit():
                    continue
                codes = [str(item).strip().upper() for item in v] if isinstance(v, list) else [str(v).strip().upper()]
                if "312" in codes or any(any(m in c for m in wars_markers) for c in codes):
                    wars_carriage_no = int(str(k).strip())
                    _add_car(k)
                    break

    unavailable_carriages: List[int] = []
    seen_unavail: set[int] = set()
    for w in (sklad_data.get("wagonyNiedostepne") or []):
        s = str(w or "").strip()
        if s.isdigit():
            val = int(s)
            if val > 0 and val not in seen_unavail:
                seen_unavail.add(val)
                unavailable_carriages.append(val)

    return carriage_order, unavailable_carriages, wars_carriage_no


def select_grm_target_wagons(
    sklad_data: Dict[str, Any],
    ticket_class: int = TARGET_CLASS,
) -> Tuple[List[Tuple[str, str]], bool]:
    """
    Extracts authoritative available (wagon_no, schema_id) pairs for ticket_class from
    /grm/sklad/wbnet/ JSON, skipping wagonyNiedostepne, wrong class, and WARS/sleepers.
    Returns (targets, had_class_wagons_key).
    """
    class_key = "klasa1" if int(ticket_class) == 1 else "klasa2"
    has_key = class_key in sklad_data
    raw_class_wagons = sklad_data.get(class_key) or []
    unavailable = {str(w).strip() for w in (sklad_data.get("wagonyNiedostepne") or [])}
    raw_schemat = sklad_data.get("wagonySchemat") or {}
    schemat_map = (
        {str(k).strip(): str(v).strip() for k, v in raw_schemat.items()}
        if isinstance(raw_schemat, dict)
        else {}
    )

    # Filter out pure WARS/sleeper wagons if detailed metadata is present in 'wagony'
    service_wagons = set()
    raw_wagony = sklad_data.get("wagony")
    if isinstance(raw_wagony, list):
        for w in raw_wagony:
            if isinstance(w, dict):
                w_no = str(w.get("nr", w.get("number", ""))).strip()
                w_type = str(w.get("typ", w.get("type", ""))).upper()
                if w_no and any(skip in w_type for skip in ["WR", "WARS", "WL", "BC"]):
                    service_wagons.add(w_no)

    targets: List[Tuple[str, str]] = []
    seen = set()
    for w in raw_class_wagons:
        w_no = str(w).strip()
        if not w_no or w_no in seen or w_no in unavailable or w_no in service_wagons:
            continue
        schema_id = schemat_map.get(w_no, "")
        if not schema_id:
            continue
        seen.add(w_no)
        targets.append((w_no, schema_id))

    return targets, has_key


def sanitize_filename(name: str) -> str:
    """Sanitize station/train labels into safe cross-platform filenames."""
    cleaned = re.sub(r"[^a-zA-Z0-9._-]+", "_", name.strip())
    return cleaned.strip("_")[:120] or "snapshot"


def shift_query_time(departure_time: str, offset_minutes: int = -10) -> str:
    """Shifts HH:MM departure time by offset_minutes (default -10 min), clamped at 00:00."""
    clean_time = (departure_time or "").strip() or "12:00"
    m_time = re.match(r"^(\d{1,2}):(\d{2})$", clean_time)
    if not m_time:
        return clean_time
    hh, mm = int(m_time.group(1)), int(m_time.group(2))
    total_min = max(0, min(23 * 60 + 59, hh * 60 + mm + offset_minutes))
    return f"{total_min // 60:02d}:{total_min % 60:02d}"


_EIC_APP_VERSION: str = "1.6.31"


def get_eic_app_version() -> str:
    """Returns the latest known e-IC 2.0 SPA app-version header (dynamically updated during Playwright scans)."""
    return _EIC_APP_VERSION


def update_eic_app_version(version: Optional[str]) -> None:
    """Updates the runtime e-IC app-version header when captured from live api-gateway requests."""
    global _EIC_APP_VERSION
    raw = (version or "").strip()
    if raw and re.match(r"^\d+\.\d+\.\d+(?:[-_a-zA-Z0-9]+)?$", raw):
        _EIC_APP_VERSION = raw.split("_", 1)[0]


def normalize_hhmm(raw: Optional[str]) -> Optional[str]:
    """Normalizes H:MM or HH:MM (with optional :SS) to HH:MM, returning None if invalid."""
    m = re.match(r"^(\d{1,2}):(\d{2})(?::\d{2})?$", (raw or "").strip())
    if not m:
        return None
    hh, mm = int(m.group(1)), int(m.group(2))
    if not (0 <= hh <= 23 and 0 <= mm <= 59):
        return None
    return f"{hh:02d}:{mm:02d}"


def build_eic_search_url(
    from_eva: str,
    to_eva: str,
    date_str: str,
    departure_time: str,
    direct_only: bool = True,
    passenger_count: int = 1,
) -> str:
    """
    Builds a pre-filled e-IC 2.0 connection search URL using official EVA station codes.
    Verified live: e-IC encodes K adults (clamped to max 6 per booking) as semicolon-separated
    discount codes in `ticket100` (e.g. K=3 -> `ticket100=1010;1010;1010`).
    """
    clean_date = (date_str or "").strip()
    if "." in clean_date:
        parts = clean_date.split(".")
        if len(parts) == 3 and len(parts[2]) == 4:
            clean_date = f"{parts[2]}-{parts[1]}-{parts[0]}"

    query_time = shift_query_time(departure_time, offset_minutes=-10)
    polbez = "1" if direct_only else "0"
    clamped_pax = max(1, min(6, int(passenger_count or 1)))
    ticket100_val = ";".join(["1010"] * clamped_pax)

    return (
        f"https://ebilet.intercity.pl/wyszukiwanie?"
        f"dwyj={clean_date}&swyj={(from_eva or '').strip()}&sprzy={(to_eva or '').strip()}&"
        f"time={query_time}&przy=0&sprzez=&ticket100={ticket100_val}&ticket50=&polbez={polbez}"
    )


def parse_grm_url_template(sklad_url: str, svg_url: str = "") -> Optional[Dict[str, str]]:
    """
    Extracts host, train category (e.g. IC/EIP/EIC/TLK), and train number from a captured
    /grm/sklad/wbnet/ or /grm/wagon/svg/wbnet(_v2)/ URL.
    """
    pattern = re.compile(r"^(https?://[^/]+)/grm/(?:sklad/wbnet|wagon/svg/wbnet(?:_v2)?)/([^/]+)/([^/]+)/")
    for candidate in (sklad_url or "", svg_url or ""):
        m = pattern.match(candidate.strip())
        if m:
            return {
                "host": m.group(1),
                "category": m.group(2),
                "train_no": m.group(3),
            }
    return None


def parse_grm_iframe_url(iframe_url: str) -> Optional[Dict[str, str]]:
    """
    Extracts GRM API parameters from an embedded grm-bb.intercity.pl iframe URL.
    """
    from urllib.parse import parse_qs, urlparse

    raw = (iframe_url or "").strip()
    if not raw or "grm" not in raw.lower():
        return None
    try:
        parsed = urlparse(raw)
        qs = parse_qs(parsed.query)
    except Exception:
        return None

    def _first(key: str) -> str:
        vals = qs.get(key) or qs.get(f"trains[0].{key}") or []
        return str(vals[0]).strip() if vals else ""

    category = _first("category")
    train_no = _first("number") or _first("trainNumber")
    from_epa = _first("fromStationCode")
    to_epa = _first("toStationCode")
    dep_raw = _first("firstStationDateTime")
    arr_raw = _first("lastStationDateTime")
    if not (category and train_no and from_epa and to_epa and dep_raw and arr_raw):
        return None

    def _compact_dt(val: str) -> Optional[str]:
        m = re.match(r"^(\d{4})-(\d{2})-(\d{2})[T\s]+(\d{2}):(\d{2})", val.strip())
        if not m:
            return None
        return "".join(m.groups())

    dep_dt = _compact_dt(dep_raw)
    arr_dt = _compact_dt(arr_raw)
    if not dep_dt or not arr_dt:
        return None

    parlament = _first("parlament").lower()
    if parlament not in ("true", "false"):
        parlament = "false"

    return {
        "api_host": "https://api-gateway.intercity.pl",
        "category": category,
        "train_no": train_no,
        "from_epa": from_epa,
        "to_epa": to_epa,
        "dep_dt": dep_dt,
        "arr_dt": arr_dt,
        "parlament": parlament,
        "api_key": _first("apiKey"),
    }


def format_grm_datetime(date_yyyy_mm_dd: str, hh_mm: str) -> Optional[str]:
    """Formats YYYY-MM-DD (or DD.MM.YYYY) and H:MM/HH:MM into 12-digit YYYYMMDDHHMM for GRM URLs."""
    clean_date = (date_yyyy_mm_dd or "").strip()
    if "." in clean_date:
        parts = clean_date.split(".")
        if len(parts) == 3 and len(parts[2]) == 4:
            clean_date = f"{parts[2]}-{parts[1]}-{parts[0]}"
    m_date = re.match(r"^(\d{4})-(\d{2})-(\d{2})$", clean_date)
    m_time = re.match(r"^(\d{1,2}):(\d{2})$", (hh_mm or "").strip())
    if not m_date or not m_time:
        return None
    hh, mm = int(m_time.group(1)), int(m_time.group(2))
    if not (0 <= hh <= 23 and 0 <= mm <= 59):
        return None
    return f"{m_date.group(1)}{m_date.group(2)}{m_date.group(3)}{hh:02d}{mm:02d}"


def build_grm_sklad_url(
    template: Dict[str, str],
    from_epa: str,
    to_epa: str,
    dep_dt: str,
    arr_dt: str,
    use_v2: bool = False,
    parlament: str = "false",
) -> str:
    """
    Builds /grm/sklad/wbnet/{category}/{train_no}/... URL.
    Legacy (use_v2=False): /{arr_dt}/{from_epa}/{dep_dt}/{to_epa}
    V2 (use_v2=True): /{dep_dt}/{from_epa}/{arr_dt}/{to_epa}/{parlament}
    """
    if use_v2:
        return (
            f"{template['host']}/grm/sklad/wbnet/{template['category']}/{template['train_no']}/"
            f"{dep_dt}/{from_epa}/{arr_dt}/{to_epa}/{parlament}"
        )
    return (
        f"{template['host']}/grm/sklad/wbnet/{template['category']}/{template['train_no']}/"
        f"{arr_dt}/{from_epa}/{dep_dt}/{to_epa}"
    )


def build_grm_svg_url(
    template: Dict[str, str],
    wagon_no: str,
    schema_id: str,
    from_epa: str,
    to_epa: str,
    dep_dt: str,
    arr_dt: str,
    use_v2: bool = False,
    parlament: str = "false",
) -> str:
    """
    Builds /grm/wagon/svg/wbnet(_v2)/{category}/{train_no}/{wagon_no}/{schema_id}/{dep_dt}/{arr_dt}/{from_epa}/{to_epa}[/{parlament}].
    """
    if use_v2:
        return (
            f"{template['host']}/grm/wagon/svg/wbnet_v2/{template['category']}/{template['train_no']}/"
            f"{wagon_no}/{schema_id}/{dep_dt}/{arr_dt}/{from_epa}/{to_epa}/{parlament}"
        )
    return (
        f"{template['host']}/grm/wagon/svg/wbnet/{template['category']}/{template['train_no']}/"
        f"{wagon_no}/{schema_id}/{dep_dt}/{arr_dt}/{from_epa}/{to_epa}"
    )
