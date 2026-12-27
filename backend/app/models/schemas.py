"""Pydantic schemas for API request/response models."""
from typing import Any, Dict, List, Optional
from pydantic import BaseModel, Field

from backend.app.models.domain import SeatFilterPrefs


class AnalyzeRequest(BaseModel):
    from_station: str
    to_station: str
    date: str = "2026-11-15"
    train_no: str = "IC 3520"
    dep_time: Optional[str] = None
    mode: str = "mock_classic"  # "mock_classic", "mock_overlap", "mock_standing", "live"
    profile: str = "BALANCED"  # "BALANCED", "MINIMAL_WALKING", "MINIMAL_TRANSFERS", "MAX_PRIVACY"
    ticket_class: int = Field(default=2, ge=1, le=2)
    passenger_count: int = Field(default=1, ge=1, le=8)
    group_mode: str = "TOGETHER"  # "TOGETHER" | "SPLIT_ALLOWED"
    headless: Optional[bool] = None
    show_browser: Optional[bool] = None
    seat_filters: SeatFilterPrefs = Field(default_factory=SeatFilterPrefs)


class StepResponse(BaseModel):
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
    booking_url: Optional[str] = None
    standing_status: Optional[str] = None
    adjacent_free_ratio: Optional[float] = None
    compartment_free_ratio: Optional[float] = None
    privacy_label: Optional[str] = None
    passenger_index: int = 1
    group_seats: List[str] = []
    group_seat_uids: List[str] = []
    proximity_label: Optional[str] = None


SeatBlockSchema = StepResponse


class StrategyResponse(BaseModel):
    rank: int
    title: str
    total_score: float
    transfers_count: int
    total_standing_min: int
    carriages_used: List[int]
    steps: List[StepResponse]
    purchase_instructions: List[str] = []
    tickets_to_buy: List[str] = []
    passenger_count: int = 1
    group_mode: str = "TOGETHER"
    group_summary: Optional[str] = None
    passenger_plans: List[Dict[str, Any]] = Field(default_factory=list)


RouteRecommendationSchema = StrategyResponse


class SeatAvailability(BaseModel):
    seat_uid: str
    carriage_no: int
    seat_no: str
    seat_tags: List[str] = []
    availability: List[int]


class AnalyzeResponse(BaseModel):
    analysis_id: Optional[str] = None
    train_number: Optional[str] = None
    stations: List[str]
    segments: List[dict]
    strategies: List[StrategyResponse]
    seat_matrix: List[SeatAvailability]
    raw_availability_report: Optional[str] = None
    purchase_instructions: List[str] = []
    fast_path_used: bool = False
    total_route_segments: int = 0
    full_route_booking_url: Optional[str] = None
    full_route_standing_status: Optional[str] = None
    no_seatmap_mode: bool = False
    bike_suggestion: Optional[str] = None
    carriage_order: List[int] = Field(default_factory=list)
    unavailable_carriages: List[int] = Field(default_factory=list)
    wars_carriage_no: Optional[int] = None
    wagon_layouts: Dict[str, Any] = Field(default_factory=dict)
    passenger_count: int = 1
    group_mode: str = "TOGETHER"
    excluded_carriages: List[int] = Field(default_factory=list)
    excluded_seats: List[str] = Field(default_factory=list)
    distinct_profiles: List[str] = Field(default_factory=list)


OptimizationResponse = AnalyzeResponse


class ManualMapRequest(BaseModel):
    raw_text: str
    profile: str = "BALANCED"
    passenger_count: int = Field(default=1, ge=1, le=8)
    group_mode: str = "TOGETHER"
    seat_filters: SeatFilterPrefs = Field(default_factory=SeatFilterPrefs)
    excluded_carriages: List[int] = Field(default_factory=list)
    excluded_seats: List[str] = Field(default_factory=list)


class LiveOptimizeRequest(BaseModel):
    from_station: str
    to_station: str
    date: str
    day_offset: int = 0
    time: Optional[str] = "12:00"
    train_number: Optional[str] = "IC 3520"
    ticket_class: int = Field(default=2, ge=1, le=2)
    profile: str = "BALANCED"
    passenger_count: int = Field(default=1, ge=1, le=8)
    group_mode: str = "TOGETHER"
    headless: bool = True
    show_browser: Optional[bool] = None
    force_full_scan: bool = False
    scan_id: Optional[str] = None
    seat_filters: SeatFilterPrefs = Field(default_factory=SeatFilterPrefs)


class RecomputeRequest(BaseModel):
    analysis_id: Optional[str] = None
    profile: str = "BALANCED"
    passenger_count: int = Field(default=1, ge=1, le=8)
    group_mode: str = "TOGETHER"
    seat_filters: SeatFilterPrefs = Field(default_factory=SeatFilterPrefs)
    excluded_carriages: List[int] = Field(default_factory=list)
    excluded_seats: List[str] = Field(default_factory=list)


class CancelScanRequest(BaseModel):
    scan_id: Optional[str] = None


class TrainStopItem(BaseModel):
    seq: int
    name: str
    arrival_time: str = ""
    departure_time: str = ""
    eva_code: str = ""
    day_offset: int = 0


class TrainRouteResponse(BaseModel):
    train_number: str
    travel_date: str
    stops: List[TrainStopItem]
    formatted_route: str


class HealthResponse(BaseModel):
    status: str = "ok"


class StationSearchResult(BaseModel):
    name: str
    eva_code: str
