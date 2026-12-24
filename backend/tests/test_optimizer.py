"""
Tests for the SeatOptimizer (solver.py).

5 rigorous tests verifying the algorithm's intelligence:
1. Single seat covering whole route -> 0 transfers
2. Classic B-C block -> same-carriage transfer in wagon 10
3. Overlapping windows -> early transfer at D, prefer nearby wagon 7 over distant wagon 2
4. Standing fallback -> STANDING step on fully booked segment C-D
5. Disconnected EZT units -> avoid crossing unit boundary 8->9
"""
import pytest
from backend.app.models.domain import OptimizationProfile
from backend.app.optimizer.solver import (
    solve_top_strategies,
    SeatMeta,
    OptimizerConfig,
)
from backend.app.scraper.mock_provider import (
    scenario_classic_b_c_block,
    scenario_overlapping_windows_and_proximity,
    scenario_standing_corridor_fallback,
    scenario_disconnected_units,
    STATION_NAMES_7,
)


class TestSingleSeatWholeRoute:
    """Test 1: If one seat is free for 100% of route A-G, transfers_count must be 0."""

    def test_single_seat_whole_route(self):
        station_names = STATION_NAMES_7
        segment_durations = [30, 30, 30, 30, 30, 30]

        availability_matrix = {
            "5_20": [1, 1, 1, 1, 1, 1],  # Free the whole route
        }
        seats_meta = {
            "5_20": SeatMeta(seat_uid="5_20", carriage_no=5, seat_no="20"),
        }

        strategies = solve_top_strategies(
            availability_matrix, seats_meta, station_names, segment_durations
        )

        assert len(strategies) >= 1, "Should find at least 1 strategy"
        best = strategies[0]
        assert best.transfers_count == 0, f"Expected 0 transfers, got {best.transfers_count}"
        assert best.total_standing_min == 0, "Should not need to stand"
        assert len(best.steps) == 1, f"Expected 1 step, got {len(best.steps)}"
        assert best.steps[0].seat_uid == "5_20"
        assert best.steps[0].from_station_idx == 0
        assert best.steps[0].to_station_idx == 6
        assert best.title == "100% trasy bez przesiadek"
        assert "Złoty Strzał" not in best.title


class TestClassicBCBlock:
    """Test 2: Classic B-C block scenario — algorithm must transfer within carriage 10."""

    def test_classic_b_c_block_same_carriage(self):
        avail, meta, names, durations = scenario_classic_b_c_block()

        strategies = solve_top_strategies(avail, meta, names, durations)

        assert len(strategies) >= 1
        best = strategies[0]

        # The algorithm must cover the entire route A -> G
        assert best.steps[0].from_station_idx == 0
        assert best.steps[-1].to_station_idx == 6

        # All carriages used should be wagon 10 only
        assert best.carriages_used == [10], f"Expected [10], got {best.carriages_used}"

        # Must use both seats 10_12 and 10_14
        seat_uids_used = {s.seat_uid for s in best.steps}
        assert "10_12" in seat_uids_used, "Must use seat 10_12"
        assert "10_14" in seat_uids_used, "Must use seat 10_14"

        # Seat 10_12 must be used for the C-G segment (last leg to end)
        final_step = best.steps[-1]
        assert final_step.seat_uid == "10_12", f"Final step should be on 10_12, got {final_step.seat_uid}"
        assert final_step.to_station_idx == 6, "Final step must reach station G"


class TestOverlappingWindowsAndProximity:
    """Test 3: Overlapping windows — early transfer at D, prefer wagon 7 over wagon 2."""

    def test_overlapping_window_early_transfer_and_carriage_proximity(self):
        avail, meta, names, durations = scenario_overlapping_windows_and_proximity()

        strategies = solve_top_strategies(avail, meta, names, durations)

        assert len(strategies) >= 1
        best = strategies[0]

        # Route must be fully covered A -> G
        assert best.steps[0].from_station_idx == 0
        assert best.steps[-1].to_station_idx == 6

        # Step 1: Start on seat 8_13 (A to C)
        step1 = best.steps[0]
        assert step1.seat_uid == "8_13", f"First step should be 8_13, got {step1.seat_uid}"
        assert step1.from_station_idx == 0  # A
        assert step1.to_station_idx == 2    # C

        # Step 2: Transfer at C to seat 6_40
        step2 = best.steps[1]
        assert step2.seat_uid == "6_40", f"Second step should be 6_40, got {step2.seat_uid}"
        assert step2.from_station_idx == 2  # C

        # KEY: Step 2 should end at D (not F!), enabling early transfer
        assert step2.to_station_idx == 3, (
            f"Second step should end at station D (idx 3), got {step2.to_station_idx}. "
            "Algorithm should prefer early transfer to a seat free until the end."
        )

        # Step 3: Transfer at D to seat 7_24 (nearby wagon 7, NOT distant wagon 2!)
        step3 = best.steps[2]
        assert step3.seat_uid == "7_24", (
            f"Third step should be 7_24 (wagon 7, nearby), got {step3.seat_uid}. "
            "Algorithm must prefer wagon 7 over distant wagon 2!"
        )
        assert step3.from_station_idx == 3  # D
        assert step3.to_station_idx == 6    # G (end)


class TestStandingFallback:
    """Test 4: When 100% seats are booked on C-D, algorithm must insert STANDING step."""

    def test_standing_fallback_when_100_percent_booked(self):
        avail, meta, names, durations = scenario_standing_corridor_fallback()

        strategies = solve_top_strategies(avail, meta, names, durations)

        assert len(strategies) >= 1, "Algorithm must NOT return None or crash"
        best = strategies[0]

        # Route must be fully covered A -> G
        assert best.steps[0].from_station_idx == 0
        assert best.steps[-1].to_station_idx == 6

        # There must be a STANDING step covering segment C-D (index 2)
        standing_steps = [s for s in best.steps if s.is_standing]
        assert len(standing_steps) >= 1, "Must have at least one STANDING step"

        # The standing step must cover segment index 2 (C-D)
        standing_segments = set()
        for ss in standing_steps:
            for seg_idx in range(ss.from_station_idx, ss.to_station_idx):
                standing_segments.add(seg_idx)
        assert 2 in standing_segments, "STANDING must cover segment 2 (C-D)"

        # Standing minutes should be > 0
        assert best.total_standing_min > 0

        # There should also be normal seated steps before C and after D
        seated_steps = [s for s in best.steps if not s.is_standing]
        assert len(seated_steps) >= 2, "Should have seated steps before and after standing"


class TestDisconnectedEZTsPenalty:
    """Test 5: Disconnected EZT units — must avoid crossing wagon 8 -> 9 boundary."""

    def test_disconnected_ezts_penalty(self):
        avail, meta, names, durations, config = scenario_disconnected_units()

        strategies = solve_top_strategies(
            avail, meta, names, durations, config=config
        )

        assert len(strategies) >= 1
        best = strategies[0]

        # Route must be fully covered A -> D
        assert best.steps[0].from_station_idx == 0
        assert best.steps[-1].to_station_idx == 3

        # First step should start on wagon 8 (seat 8_10)
        assert best.steps[0].seat_uid == "8_10"

        # Second step must NOT be seat 9_20 (crosses EZT boundary)
        # It should be 7_15 or 6_30 (same unit as wagon 8)
        second_step = best.steps[1]
        assert second_step.seat_uid != "9_20", (
            f"Algorithm chose seat {second_step.seat_uid} crossing the EZT boundary! "
            "Must prefer 7_15 or 6_30 in the same unit."
        )
        assert second_step.seat_uid in ("7_15", "6_30"), (
            f"Expected 7_15 or 6_30, got {second_step.seat_uid}"
        )


class TestProfilesAndCarriageDiversity:
    """Test 6 & 7: Optimization profiles affect penalties and Top-3 prefers distinct carriages."""

    def test_top_k_prefers_distinct_carriages_for_full_route_seats(self):
        station_names = ["A", "B", "C", "D"]
        segment_durations = [30, 30, 30]
        avail = {
            "3_11": [1, 1, 1],
            "3_12": [1, 1, 1],
            "5_21": [1, 1, 1],
            "7_31": [1, 1, 1],
        }
        meta = {
            uid: SeatMeta(seat_uid=uid, carriage_no=int(uid.split("_")[0]), seat_no=uid.split("_")[1], compartment_no=1)
            for uid in avail
        }
        strategies = solve_top_strategies(avail, meta, station_names, segment_durations, top_k=3)
        assert len(strategies) == 3
        chosen_carriages = [s.carriages_used[0] for s in strategies]
        assert len(set(chosen_carriages)) == 3, f"Expected 3 distinct carriages in Top-3, got {chosen_carriages}"

    def test_minimal_walking_profile_penalizes_far_carriage_heavily(self):
        from backend.app.models.domain import OptimizationProfile
        from backend.app.optimizer.solver import calculate_transfer_penalty

        s_a = SeatMeta(seat_uid="3_11", carriage_no=3, seat_no="11", compartment_no=1)
        s_b = SeatMeta(seat_uid="8_55", carriage_no=8, seat_no="55", compartment_no=5)

        p_bal = calculate_transfer_penalty(s_a, s_b, False, OptimizerConfig(profile=OptimizationProfile.BALANCED))
        p_walk = calculate_transfer_penalty(s_a, s_b, False, OptimizerConfig(profile=OptimizationProfile.MINIMAL_WALKING))
        p_trans = calculate_transfer_penalty(s_a, s_b, False, OptimizerConfig(profile=OptimizationProfile.MINIMAL_TRANSFERS))

        assert p_walk > p_bal * 2.5
        assert p_trans != p_bal


class TestStandingMergingAndPluralization:
    """Tests for merging adjacent standing blocks, accurate transfer counting, and Polish pluralization."""

    def test_consecutive_standing_segments_merged_and_transfers_count_accurate(self):
        from backend.app.optimizer.solver import calculate_transfer_penalty

        # 5 segments across 6 stations: segments 1, 2, 3 (Wrzesnia->Slupca->Konin->Kolo) completely booked
        station_names = [
            "Poznań Główny",
            "Września",
            "Słupca",
            "Konin",
            "Koło",
            "Warszawa Centralna",
        ]
        segment_durations = [44, 13, 15, 14, 95]  # 13+15+14 = 42m continuous corridor
        avail = {
            "11_14": [1, 0, 0, 0, 0],
            "12_36": [0, 0, 0, 0, 1],
        }
        meta = {
            "11_14": SeatMeta(seat_uid="11_14", carriage_no=11, seat_no="14", compartment_no=1),
            "12_36": SeatMeta(seat_uid="12_36", carriage_no=12, seat_no="36", compartment_no=3),
        }

        strategies = solve_top_strategies(avail, meta, station_names, segment_durations)
        assert len(strategies) >= 1
        best = strategies[0]

        # Must merge segments 1, 2, 3 into ONE standing step Wrzesnia -> Kolo (42 min)
        assert len(best.steps) == 3
        assert best.steps[0].seat_uid == "11_14"
        assert best.steps[1].is_standing is True
        assert best.steps[1].from_station_name == "Września"
        assert best.steps[1].to_station_name == "Koło"
        assert best.steps[1].duration_min == 42
        assert best.steps[2].seat_uid == "12_36"

        # 2 seated steps -> 1 transfer (not inflated by standing intermediate hops)
        assert best.transfers_count == 1
        assert best.total_standing_min == 42
        assert "1 przesiadka" in best.title
        assert "42 min" in best.title
        assert len(best.purchase_instructions) == 3
        assert len(best.tickets_to_buy) == 2

        # Standing -> Standing transition carries zero penalty
        st_meta = SeatMeta(seat_uid="STANDING", carriage_no=0, seat_no="KORYTARZ")
        assert calculate_transfer_penalty(st_meta, st_meta, True, OptimizerConfig()) == 0.0

    def test_format_transfers_pl_all_cases(self):
        from backend.app.optimizer.solver import format_transfers_pl

        assert format_transfers_pl(0) == "bez przesiadek"
        assert format_transfers_pl(1) == "1 przesiadka"
        assert format_transfers_pl(2) == "2 przesiadki"
        assert format_transfers_pl(3) == "3 przesiadki"
        assert format_transfers_pl(4) == "4 przesiadki"
        assert format_transfers_pl(5) == "5 przesiadek"
        assert format_transfers_pl(11) == "11 przesiadek"
        assert format_transfers_pl(12) == "12 przesiadek"
        assert format_transfers_pl(14) == "14 przesiadek"
        assert format_transfers_pl(21) == "21 przesiadek"
        assert format_transfers_pl(22) == "22 przesiadki"
        assert format_transfers_pl(25) == "25 przesiadek"

    def test_short_route_partial_availability_never_returns_empty_strategies(self):
        # Reproduces IC 7200 Poznań Główny -> Konin (56 min total, seg 3 Słupca->Konin sold out)
        station_names = ["Poznań Główny", "Swarzędz", "Września", "Słupca", "Konin"]
        segment_durations = [9, 21, 12, 14]
        avail = {
            "12_13": [1, 0, 0, 0],
            "14_32": [0, 1, 1, 0],
        }
        meta = {
            "12_13": SeatMeta(seat_uid="12_13", carriage_no=12, seat_no="13", compartment_no=1),
            "14_32": SeatMeta(seat_uid="14_32", carriage_no=14, seat_no="32", compartment_no=3),
        }

        strategies = solve_top_strategies(avail, meta, station_names, segment_durations)
        assert len(strategies) >= 1
        assert all(any(not step.is_standing for step in st.steps) for st in strategies)
        # Rank 1 must choose 14_32 (33 min seated Swarzędz -> Słupca, 59% of trip) over 9-min 12_13
        best = strategies[0]
        best_uids = {step.seat_uid for step in best.steps}
        assert "14_32" in best_uids
        assert best.total_standing_min == 23  # 9m + 14m standing

    def test_standing_route_diversity_picks_distinct_carriages(self):
        station_names = ["Poznań Główny", "Swarzędz", "Września", "Słupca", "Konin"]
        segment_durations = [9, 21, 12, 14]
        avail = {
            "12_11": [1, 0, 0, 0],
            "14_32": [0, 1, 1, 0],
            "22_93": [1, 0, 0, 0],
        }
        meta = {
            "12_11": SeatMeta(seat_uid="12_11", carriage_no=12, seat_no="11", compartment_no=1),
            "14_32": SeatMeta(seat_uid="14_32", carriage_no=14, seat_no="32", compartment_no=3),
            "22_93": SeatMeta(seat_uid="22_93", carriage_no=22, seat_no="93", compartment_no=9),
        }
        strategies = solve_top_strategies(avail, meta, station_names, segment_durations, top_k=3)
        assert len(strategies) == 3
        chosen_carriages = [s.carriages_used[0] for s in strategies]
        assert chosen_carriages == [14, 12, 22]

    def test_minimal_transfers_does_not_add_more_transfers_than_balanced_on_standing_route(self):
        station_names = ["A", "B", "C", "D", "E", "F"]
        segment_durations = [35, 30, 40, 45, 50]
        avail = {
            "10_11": [0, 1, 1, 0, 0],
            "10_12": [0, 0, 0, 1, 1],
            "11_21": [0, 0, 1, 1, 1],
        }
        meta = {
            "10_11": SeatMeta(seat_uid="10_11", carriage_no=10, seat_no="11", compartment_no=1),
            "10_12": SeatMeta(seat_uid="10_12", carriage_no=10, seat_no="12", compartment_no=2),
            "11_21": SeatMeta(seat_uid="11_21", carriage_no=11, seat_no="21", compartment_no=2),
        }
        bal = solve_top_strategies(
            avail, meta, station_names, segment_durations,
            config=OptimizerConfig(profile=OptimizationProfile.BALANCED),
        )
        min_tr = solve_top_strategies(
            avail, meta, station_names, segment_durations,
            config=OptimizerConfig(profile=OptimizationProfile.MINIMAL_TRANSFERS),
        )
        assert bal and min_tr
        assert min_tr[0].transfers_count <= bal[0].transfers_count


class TestIntraCarriageContinuityAndOrder:
    """Tests for same-carriage seat proximity, neighbor-aware pruning, carriage_order, and MAX_PRIVACY continuity."""

    def test_opole_lubliniec_koluszki_prefers_adjacent_seat_11_85_across_all_profiles(self):
        station_names = ["Opole Główne", "Lubliniec", "Koluszki"]
        segment_durations = [40, 80]
        avail = {
            "11_89": [1, 0],
            "11_81": [0, 1],
            "11_85": [0, 1],
            "10_65": [0, 1],
        }
        meta = {
            "11_89": SeatMeta(seat_uid="11_89", carriage_no=11, seat_no="89", compartment_no=8),
            "11_81": SeatMeta(seat_uid="11_81", carriage_no=11, seat_no="81", compartment_no=8),
            "11_85": SeatMeta(seat_uid="11_85", carriage_no=11, seat_no="85", compartment_no=8),
            "10_65": SeatMeta(seat_uid="10_65", carriage_no=10, seat_no="65", compartment_no=6),
        }

        for profile in (
            OptimizationProfile.BALANCED,
            OptimizationProfile.MINIMAL_WALKING,
            OptimizationProfile.MINIMAL_TRANSFERS,
        ):
            strategies = solve_top_strategies(
                avail,
                meta,
                station_names,
                segment_durations,
                config=OptimizerConfig(profile=profile),
                top_k=3,
            )
            assert len(strategies) >= 1
            best = strategies[0]
            assert [s.seat_uid for s in best.steps] == ["11_89", "11_85"], (
                f"Profile {profile}: expected ['11_89', '11_85'], got {[s.seat_uid for s in best.steps]}"
            )

        # Under MAX_PRIVACY with explicit open/paired layout (85 next to 89, 81 next to occupied 82),
        # privacy is equal so MAX_PRIVACY also selects 11_89 -> 11_85 (never 10_65 or 11_81).
        paired_layout = {
            "11": {
                "carriage_no": 11,
                "layout_type": "open",
                "seats": [
                    {"seat_no": "81", "x": 40.0, "y": 20.0, "compartment": 8, "neighbors": ["82"], "tags": []},
                    {"seat_no": "82", "x": 40.0, "y": 56.0, "compartment": 8, "neighbors": ["81"], "tags": []},
                    {"seat_no": "85", "x": 84.0, "y": 56.0, "compartment": 8, "neighbors": ["89"], "tags": []},
                    {"seat_no": "89", "x": 84.0, "y": 20.0, "compartment": 8, "neighbors": ["85"], "tags": []},
                ],
            }
        }
        max_priv_strategies = solve_top_strategies(
            avail,
            meta,
            station_names,
            segment_durations,
            config=OptimizerConfig(profile=OptimizationProfile.MAX_PRIVACY),
            wagon_layouts=paired_layout,
            top_k=3,
        )
        assert len(max_priv_strategies) >= 1
        assert [s.seat_uid for s in max_priv_strategies[0].steps] == ["11_89", "11_85"]

    def test_opole_lubliniec_koluszki_pruning_pressure_preserves_handoff_seat_11_85(self):
        station_names = ["Opole Główne", "Lubliniec", "Koluszki"]
        segment_durations = [40, 80]
        avail = {
            "11_89": [1, 0],
            "11_81": [0, 1],
            "11_82": [0, 1],
            "11_83": [0, 1],
            "11_85": [0, 1],
            "11_86": [0, 1],
        }
        meta = {
            uid: SeatMeta(seat_uid=uid, carriage_no=11, seat_no=uid.split("_")[1], compartment_no=8)
            for uid in avail
        }
        wagon_layouts = {
            "11": {
                "carriage_no": 11,
                "layout_type": "compartment",
                "seats": [
                    {"seat_no": "81", "x": 40.0, "y": 20.0, "compartment": 8, "neighbors": ["85"], "tags": []},
                    {"seat_no": "82", "x": 84.0, "y": 20.0, "compartment": 8, "neighbors": ["86"], "tags": []},
                    {"seat_no": "83", "x": 40.0, "y": 92.0, "compartment": 8, "neighbors": ["85"], "tags": []},
                    {"seat_no": "85", "x": 40.0, "y": 56.0, "compartment": 8, "neighbors": ["81", "83", "89"], "tags": []},
                    {"seat_no": "86", "x": 84.0, "y": 56.0, "compartment": 8, "neighbors": ["82"], "tags": []},
                    {"seat_no": "89", "x": 84.0, "y": 92.0, "compartment": 8, "neighbors": ["85"], "tags": []},
                ],
            }
        }

        strategies = solve_top_strategies(
            avail,
            meta,
            station_names,
            segment_durations,
            config=OptimizerConfig(profile=OptimizationProfile.BALANCED),
            wagon_layouts=wagon_layouts,
            top_k=3,
        )
        assert len(strategies) >= 1
        assert [s.seat_uid for s in strategies[0].steps] == ["11_89", "11_85"]

    def test_carriage_order_controls_physical_transfer_preference(self):
        station_names = ["A", "B", "C"]
        segment_durations = [40, 40]
        avail = {
            "11_11": [1, 0],
            "14_11": [0, 1],
            "10_11": [0, 1],
        }
        meta = {
            "11_11": SeatMeta(seat_uid="11_11", carriage_no=11, seat_no="11", compartment_no=1),
            "14_11": SeatMeta(seat_uid="14_11", carriage_no=14, seat_no="11", compartment_no=1),
            "10_11": SeatMeta(seat_uid="10_11", carriage_no=10, seat_no="11", compartment_no=1),
        }

        # Physical order [14, 11, 10] puts 14 and 10 both adjacent to 11 (delta_c=1);
        # whereas [11, 14, 10] puts 14 right next to 11 (delta_c=1) and 10 two cars away (delta_c=2)
        s_order_14_adj = solve_top_strategies(
            avail, meta, station_names, segment_durations,
            carriage_order=[11, 14, 10],
            top_k=1,
        )
        assert [s.seat_uid for s in s_order_14_adj[0].steps] == ["11_11", "14_11"]

        # Reverse physical order [11, 10, 14] puts 10 right next to 11 (delta_c=1) and 14 two cars away (delta_c=2)
        s_order_10_adj = solve_top_strategies(
            avail, meta, station_names, segment_durations,
            carriage_order=[11, 10, 14],
            top_k=1,
        )
        assert [s.seat_uid for s in s_order_10_adj[0].steps] == ["11_11", "10_11"]

    def test_max_privacy_stays_in_wagon_11_on_partial_leg_instead_of_jumping_to_empty_wagon_10(self):
        station_names = ["Opole Główne", "Lubliniec", "Koluszki"]
        segment_durations = [40, 80]
        avail = {
            "11_89": [1, 0],
            "11_85": [0, 1],
            "10_61": [0, 1],
            "10_62": [0, 1],
            "10_63": [0, 1],
            "10_64": [0, 1],
            "10_65": [0, 1],
            "10_66": [0, 1],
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

        strategies = solve_top_strategies(
            avail,
            meta,
            station_names,
            segment_durations,
            config=OptimizerConfig(profile=OptimizationProfile.MAX_PRIVACY),
            top_k=3,
        )
        assert len(strategies) >= 1
        assert [s.seat_uid for s in strategies[0].steps] == ["11_89", "11_85"]

    def test_minimal_transfers_never_forces_standing_when_all_legs_seated_in_same_carriage(self):
        station_names = ["A", "B", "C", "D"]
        segment_durations = [60, 60, 60]
        avail = {
            "11_89": [1, 0, 0],
            "11_85": [0, 1, 0],
            "11_91": [0, 0, 1],
        }
        meta = {
            uid: SeatMeta(
                seat_uid=uid,
                carriage_no=11,
                seat_no=uid.split("_")[1],
                compartment_no=int(uid.split("_")[1]) // 10,
            )
            for uid in avail
        }

        strategies = solve_top_strategies(
            avail,
            meta,
            station_names,
            segment_durations,
            config=OptimizerConfig(profile=OptimizationProfile.MINIMAL_TRANSFERS),
            top_k=1,
        )
        assert len(strategies) == 1
        assert strategies[0].total_standing_min == 0
        assert [s.seat_uid for s in strategies[0].steps] == ["11_89", "11_85", "11_91"]

    def test_group_together_respects_carriage_order_for_adjacent_carriages(self):
        from backend.app.optimizer.solver import solve_group_strategies

        station_names = ["A", "B"]
        segment_durations = [60]
        avail = {
            "11_11": [1],
            "14_11": [1],
            "10_11": [1],
        }
        meta = {
            uid: SeatMeta(
                seat_uid=uid,
                carriage_no=int(uid.split("_")[0]),
                seat_no="11",
                compartment_no=1,
            )
            for uid in avail
        }

        strategies = solve_group_strategies(
            avail,
            meta,
            station_names,
            segment_durations,
            passenger_count=2,
            group_mode="TOGETHER",
            carriage_order=[11, 14, 10],
            top_k=1,
        )
        assert len(strategies) >= 1
        assert set(strategies[0].carriages_used) in ({11, 14}, {14, 10})
        assert strategies[0].steps[0].proximity_label == "Sąsiednie wagony"

    def test_pruning_fallback_preserves_pkp_direct_neighbor_bidirectionally(self):
        station_names = ["A", "B", "C"]
        segment_durations = [40, 80]
        avail = {
            "11_87": [1, 0],
            "11_81": [0, 1],
            "11_82": [0, 1],
            "11_83": [0, 1],
            "11_85": [0, 1],
            "11_86": [0, 1],
        }
        meta = {
            uid: SeatMeta(
                seat_uid=uid,
                carriage_no=11,
                seat_no=uid.split("_")[1],
                compartment_no=8,
            )
            for uid in avail
        }

        strategies = solve_top_strategies(avail, meta, station_names, segment_durations, top_k=1)
        assert len(strategies) >= 1
        assert [s.seat_uid for s in strategies[0].steps] == ["11_87", "11_83"]

    def test_shared_golden_optimizer_cases(self):
        """Runs shared/golden_optimizer_cases.json identically to Android SeatOptimizerTest."""
        import json
        from pathlib import Path

        fixture_path = Path(__file__).resolve().parents[2] / "shared" / "golden_optimizer_cases.json"
        payload = json.loads(fixture_path.read_text(encoding="utf-8"))
        for case in payload["cases"]:
            avail = case["availability_matrix"]
            meta = {
                uid: SeatMeta(
                    seat_uid=uid,
                    carriage_no=int(uid.split("_")[0]),
                    seat_no=uid.split("_")[1],
                    compartment_no=int(uid.split("_")[1]) // 10 if int(uid.split("_")[1]) >= 10 else 1,
                )
                for uid in avail
            }
            profile = OptimizationProfile(case["profile"])
            strategies = solve_top_strategies(
                avail,
                meta,
                case["station_names"],
                case["segment_durations"],
                config=OptimizerConfig(profile=profile),
                carriage_order=case.get("carriage_order"),
                top_k=1,
            )
            assert strategies, f"Golden case {case['name']} returned no strategies"
            best = strategies[0]
            assert [s.seat_uid for s in best.steps] == case["expected_seat_uids"], case["name"]
            assert best.transfers_count == case["expected_transfers"], case["name"]
            assert best.total_standing_min == case["expected_standing_min"], case["name"]
