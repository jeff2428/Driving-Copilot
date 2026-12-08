#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
TASK-OSM-01：以 OpenStreetMap 道路資料預先計算測速點「接近路段」建檔腳本
=====================================================================
輸入：
- OSM 道路資料（支援 `.osm` XML 或 `.osm.pbf`）
- 測速點清單（`cloud_data/taiwan_cameras_latest.json` 或由呼叫端傳入）

輸出：
- `cloud_data/camera_approach_paths.json`（符合 HANDOFF-2 第 12.3 節資料契約）
- `cloud_data/approach_paths_report.md`（各類型貼點成功率與 unmatched 明細報告）
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import datetime
import json
import math
from pathlib import Path
import re
import sys
import xml.etree.ElementTree as ET

ROOT_DIR = Path(__file__).resolve().parent.parent
if str(ROOT_DIR) not in sys.path:
    sys.path.insert(0, str(ROOT_DIR))

from scripts.update_taiwan_road_data import compute_camera_key  # noqa: E402

EARTH_RADIUS_M = 6371000.0
GRID_CELL_DEG = 0.005
MAX_SNAP_DIST_M = 40.0
MIN_UPSTREAM_LENGTH_M = 200.0
DP_TOLERANCE_M = 3.0
MAX_FILE_SIZE_BYTES = 3 * 1024 * 1024  # 3 MB

DRIVEABLE_HIGHWAYS = {
    "motorway",
    "trunk",
    "primary",
    "secondary",
    "tertiary",
    "unclassified",
    "residential",
    "living_street",
    "motorway_link",
    "trunk_link",
    "primary_link",
    "secondary_link",
    "tertiary_link",
    "unclassified_link",
    "residential_link",
    "living_street_link",
}

UNMATCHED_REASONS = {
    "NO_ROAD_WITHIN_40M",
    "CLASS_MISMATCH",
    "DIRECTION_AMBIGUOUS",
    "TOO_SHORT",
}

CHINESE_NUM_MAP = {
    "一": "1",
    "二": "2",
    "三": "3",
    "四": "4",
    "五": "5",
    "六": "6",
    "七": "7",
    "八": "8",
    "九": "9",
    "十": "10",
}


def distance_meters(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    d_lat = math.radians(lat2 - lat1)
    d_lng = math.radians(lng2 - lng1)
    a = (
        math.sin(d_lat / 2.0) ** 2
        + math.cos(math.radians(lat1))
        * math.cos(math.radians(lat2))
        * math.sin(d_lng / 2.0) ** 2
    )
    c = 2.0 * math.atan2(math.sqrt(a), math.sqrt(max(0.0, 1.0 - a)))
    return EARTH_RADIUS_M * c


def bearing_deg(lat1: float, lng1: float, lat2: float, lng2: float) -> float:
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    d_lambda = math.radians(lng2 - lng1)
    y = math.sin(d_lambda) * math.cos(phi2)
    x = math.cos(phi1) * math.sin(phi2) - math.sin(phi1) * math.cos(phi2) * math.cos(d_lambda)
    return (math.degrees(math.atan2(y, x)) + 360.0) % 360.0


def angle_diff(deg1: float, deg2: float) -> float:
    diff = abs(deg1 - deg2) % 360.0
    return 360.0 - diff if diff > 180.0 else diff


def project_point_to_segment(
    p_lat: float,
    p_lng: float,
    a_lat: float,
    a_lng: float,
    b_lat: float,
    b_lng: float,
) -> tuple[float, float, float, float]:
    """
    將點 P 投影至有向線段 A -> B。
    回傳 (proj_lat, proj_lng, snap_dist_m, t)，其中 t in [0.0, 1.0]。
    """
    cos_lat = math.cos(math.radians((a_lat + b_lat) * 0.5))
    dx = (b_lng - a_lng) * cos_lat
    dy = b_lat - a_lat
    len_sq = dx * dx + dy * dy
    if len_sq <= 1e-16:
        return a_lat, a_lng, distance_meters(p_lat, p_lng, a_lat, a_lng), 0.0
    px = (p_lng - a_lng) * cos_lat
    py = p_lat - a_lat
    t = max(0.0, min(1.0, (px * dx + py * dy) / len_sq))
    proj_lat = a_lat + t * (b_lat - a_lat)
    proj_lng = a_lng + t * (b_lng - a_lng)
    dist = distance_meters(p_lat, p_lng, proj_lat, proj_lng)
    return proj_lat, proj_lng, dist, t


def simplify_douglas_peucker(
    points: list[tuple[float, float]],
    tolerance_m: float = DP_TOLERANCE_M,
) -> list[tuple[float, float]]:
    if len(points) <= 2:
        return list(points)

    a_lat, a_lng = points[0]
    b_lat, b_lng = points[-1]
    max_dist = -1.0
    index = 0
    for i in range(1, len(points) - 1):
        p_lat, p_lng = points[i]
        _, _, dist, _ = project_point_to_segment(p_lat, p_lng, a_lat, a_lng, b_lat, b_lng)
        if dist > max_dist:
            max_dist = dist
            index = i

    if max_dist > tolerance_m:
        left = simplify_douglas_peucker(points[: index + 1], tolerance_m)
        right = simplify_douglas_peucker(points[index:], tolerance_m)
        return left[:-1] + right
    return [points[0], points[-1]]


def _encode_signed_number(num: int) -> str:
    s_num = num << 1
    if num < 0:
        s_num = ~s_num
    out = []
    while s_num >= 0x20:
        out.append(chr((0x20 | (s_num & 0x1F)) + 63))
        s_num >>= 5
    out.append(chr(s_num + 63))
    return "".join(out)


def encode_polyline(points: list[tuple[float, float]]) -> str:
    """Google 折線編碼（精度 1e-5）。"""
    result = []
    prev_lat = 0
    prev_lng = 0
    for lat, lng in points:
        i_lat = int(round(lat * 1e5))
        i_lng = int(round(lng * 1e5))
        result.append(_encode_signed_number(i_lat - prev_lat))
        result.append(_encode_signed_number(i_lng - prev_lng))
        prev_lat = i_lat
        prev_lng = i_lng
    return "".join(result)


def decode_polyline(encoded: str) -> list[tuple[float, float]]:
    """解碼 Google 折線編碼（精度 1e-5）。"""
    points: list[tuple[float, float]] = []
    index = 0
    lat = 0
    lng = 0
    length = len(encoded)
    while index < length:
        shift = 0
        result = 0
        while True:
            b = ord(encoded[index]) - 63
            index += 1
            result |= (b & 0x1F) << shift
            shift += 5
            if b < 0x20:
                break
        d_lat = ~(result >> 1) if (result & 1) else (result >> 1)
        lat += d_lat

        shift = 0
        result = 0
        while True:
            b = ord(encoded[index]) - 63
            index += 1
            result |= (b & 0x1F) << shift
            shift += 5
            if b < 0x20:
                break
        d_lng = ~(result >> 1) if (result & 1) else (result >> 1)
        lng += d_lng

        points.append((lat / 1e5, lng / 1e5))
    return points


@dataclass(frozen=True)
class DirectedEdge:
    way_id: int
    u: int
    v: int
    u_lat: float
    u_lng: float
    v_lat: float
    v_lng: float
    length_m: float
    bearing: float
    highway: str
    ref: str
    name: str
    is_bridge: bool


class RoadGraph:
    def __init__(self, osm_timestamp: str = ""):
        self.osm_timestamp = osm_timestamp
        self.edges: list[DirectedEdge] = []
        self.incoming_by_node: dict[int, list[DirectedEdge]] = {}
        self.grid: dict[tuple[int, int], list[DirectedEdge]] = {}

    def add_edge(self, edge: DirectedEdge) -> None:
        self.edges.append(edge)
        self.incoming_by_node.setdefault(edge.v, []).append(edge)
        min_lat = min(edge.u_lat, edge.v_lat)
        max_lat = max(edge.u_lat, edge.v_lat)
        min_lng = min(edge.u_lng, edge.v_lng)
        max_lng = max(edge.u_lng, edge.v_lng)
        r0 = int(math.floor(min_lat / GRID_CELL_DEG))
        r1 = int(math.floor(max_lat / GRID_CELL_DEG))
        c0 = int(math.floor(min_lng / GRID_CELL_DEG))
        c1 = int(math.floor(max_lng / GRID_CELL_DEG))
        for r in range(r0, r1 + 1):
            for c in range(c0, c1 + 1):
                self.grid.setdefault((r, c), []).append(edge)

    def query_nearby_edges(self, lat: float, lng: float) -> list[DirectedEdge]:
        r_center = int(math.floor(lat / GRID_CELL_DEG))
        c_center = int(math.floor(lng / GRID_CELL_DEG))
        seen_ids: set[int] = set()
        candidates: list[DirectedEdge] = []
        for dr in (-1, 0, 1):
            for dc in (-1, 0, 1):
                for edge in self.grid.get((r_center + dr, c_center + dc), ()):
                    eid = id(edge)
                    if eid not in seen_ids:
                        seen_ids.add(eid)
                        candidates.append(edge)
        return candidates


def _add_way_to_graph(
    graph: RoadGraph,
    way_id: int,
    node_ids: list[int],
    tags: dict[str, str],
    nodes: dict[int, tuple[float, float]],
) -> None:
    highway = tags.get("highway", "").strip()
    if highway not in DRIVEABLE_HIGHWAYS:
        return
    if len(node_ids) < 2:
        return

    oneway_val = tags.get("oneway", "").strip().lower()
    junction_val = tags.get("junction", "").strip().lower()
    is_bridge = tags.get("bridge", "no").strip().lower() not in ("", "no", "false", "0")
    ref = tags.get("ref", "").strip()
    name = tags.get("name", "").strip()

    if oneway_val in ("-1", "reverse"):
        directions = (-1,)
    elif (
        oneway_val in ("yes", "true", "1")
        or junction_val == "roundabout"
        or (highway in ("motorway", "motorway_link") and oneway_val != "no")
    ):
        directions = (1,)
    else:
        directions = (1, -1)

    for step in directions:
        seq = node_ids if step == 1 else list(reversed(node_ids))
        for i in range(len(seq) - 1):
            u = seq[i]
            v = seq[i + 1]
            if u not in nodes or v not in nodes:
                continue
            u_lat, u_lng = nodes[u]
            v_lat, v_lng = nodes[v]
            seg_len = distance_meters(u_lat, u_lng, v_lat, v_lng)
            if seg_len <= 0.05:
                continue
            brg = bearing_deg(u_lat, u_lng, v_lat, v_lng)
            graph.add_edge(
                DirectedEdge(
                    way_id=way_id,
                    u=u,
                    v=v,
                    u_lat=u_lat,
                    u_lng=u_lng,
                    v_lat=v_lat,
                    v_lng=v_lng,
                    length_m=seg_len,
                    bearing=brg,
                    highway=highway,
                    ref=ref,
                    name=name,
                    is_bridge=is_bridge,
                )
            )


def load_osm_road_graph(osm_path: Path) -> RoadGraph:
    """載入 `.osm` XML 或 `.osm.pbf` 並建立有向道路圖。"""
    suffixes = "".join(osm_path.suffixes).lower()
    if suffixes.endswith(".osm"):
        tree = ET.parse(osm_path)
        root = tree.getroot()
        osm_timestamp = root.attrib.get("timestamp", "").strip()
        if not osm_timestamp:
            osm_timestamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
        graph = RoadGraph(osm_timestamp=osm_timestamp)
        nodes: dict[int, tuple[float, float]] = {}
        for elem in root:
            if elem.tag == "node":
                nid = int(elem.attrib["id"])
                nodes[nid] = (float(elem.attrib["lat"]), float(elem.attrib["lon"]))
            elif elem.tag == "way":
                wid = int(elem.attrib["id"])
                nd_refs: list[int] = []
                tags: dict[str, str] = {}
                for child in elem:
                    if child.tag == "nd":
                        nd_refs.append(int(child.attrib["ref"]))
                    elif child.tag == "tag":
                        tags[child.attrib["k"]] = child.attrib["v"]
                _add_way_to_graph(graph, wid, nd_refs, tags, nodes)
        return graph

    # 針對 .osm.pbf 使用 pyosmium (osmium)
    import osmium  # type: ignore[import-not-found]

    osm_timestamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    graph = RoadGraph(osm_timestamp=osm_timestamp)

    class _WayCollector(osmium.SimpleHandler):
        def __init__(self) -> None:
            super().__init__()
            self.needed_nodes: set[int] = set()
            self.raw_ways: list[tuple[int, list[int], dict[str, str]]] = []
            self.node_coords: dict[int, tuple[float, float]] = {}

        def way(self, w: osmium.osm.Way) -> None:
            hw = w.tags.get("highway")
            if hw not in DRIVEABLE_HIGHWAYS:
                return
            nds = [n.ref for n in w.nodes]
            if len(nds) < 2:
                return
            tags = {tag.k: tag.v for tag in w.tags}
            self.raw_ways.append((int(w.id), nds, tags))
            self.needed_nodes.update(nds)

        def node(self, n: osmium.osm.Node) -> None:
            nid = int(n.id)
            if nid in self.needed_nodes and n.location.valid():
                self.node_coords[nid] = (n.location.lat, n.location.lon)

    collector = _WayCollector()
    collector.apply_file(str(osm_path), locations=False)
    collector.apply_file(str(osm_path), locations=True)
    for wid, nds, tags in collector.raw_ways:
        _add_way_to_graph(graph, wid, nds, tags, collector.node_coords)
    return graph


def normalize_road_text(text: str) -> str:
    s = text.replace("臺", "台").replace(" ", "")
    for ch, digit in CHINESE_NUM_MAP.items():
        s = re.sub(rf"(國道|國|台|市道|縣道){ch}", rf"\g<1>{digit}", s)
    return s


def extract_road_tokens(address: str) -> list[str]:
    norm = normalize_road_text(address)
    tokens: list[str] = []
    for m in re.finditer(r"(國道\d+號|國\d+|台\d+[甲乙丙丁戊己]?線?|市道\d+[甲乙]?|縣道\d+[甲乙]?)", norm):
        tok = m.group(1)
        if tok.startswith("國") and not tok.startswith("國道"):
            tok = f"國道{tok[1:]}號"
        if tok.startswith("台") and not tok.endswith("線"):
            tok = f"{tok}線"
        tokens.append(tok)
    for m in re.finditer(r"([\u4e00-\u9fa5]{2,5}(?:大道|公路|快速道路|高架|路|街))", norm):
        tokens.append(m.group(1))
    return tokens


def is_freeway_camera(address: str, city: str = "") -> bool:
    if any(k in address for k in ("路口", "機慢車", "方向")):
        return False
    if city.startswith("國道"):
        return True
    norm = normalize_road_text(address)
    return bool(re.search(r"國道\d+|高速公路", norm))


def is_ramp_camera(address: str) -> bool:
    if "匝道" in address:
        return True
    if "交流道" in address and any(k in address for k in ("出口", "入口")) and "避車" not in address:
        return True
    return False


def is_elevated_camera(address: str) -> bool:
    if any(k in address for k in ("路口", "街口", "巷口", "平面", "機慢車", "橋下")):
        return False
    norm = normalize_road_text(address)
    return bool(
        re.search(
            r"高架|快速|台6[1-8]|台7[2-8]|台8[2-8]|市民大道高架|建國高架|新生高架|洲美|環河快|環東|水源快速",
            norm,
        )
    )


def is_surface_or_intersection_camera(address: str) -> bool:
    return any(k in address for k in ("路口", "街口", "巷口", "平面", "機慢車", "橋下"))


def target_approach_length_m(camera: dict) -> int:
    address = str(camera.get("address", ""))
    city = str(camera.get("city", ""))
    limit = int(camera.get("limit", 60))
    if is_freeway_camera(address, city):
        return 1300
    if limit >= 80:
        return 1200
    if limit >= 60:
        return 900
    return 720


def parse_camera_target_bearings(address: str, direct: str) -> tuple[bool, list[float]]:
    """
    解析測速點的行車方位：
    - 若為單向，回傳 (False, [允許的目標方位...])
    - 若為雙向或未指明，回傳 (True, [軸向方位列表，空串列代表任意雙向])
    """
    combined = f"{direct} {address}"
    is_freeway_5 = any(k in address for k in ("國道五號", "國道5號", "雪山隧道"))

    def _parse_single(text: str) -> list[str]:
        if any(k in text for k in ("南北雙向", "南北向", "東西雙向", "東西向", "雙向", "全線", "全向")):
            return []
        dirs: list[str] = []
        if any(k in text for k in ("北上", "往北", "南向北", "南往北")) or ("北向" in text and "北向南" not in text):
            dirs.append("N")
        if any(k in text for k in ("南下", "往南", "北向南", "北往南")) or ("南向" in text and "南向北" not in text):
            dirs.append("S")
        if any(k in text for k in ("東行", "往東", "西向東", "西往東")) or ("東向" in text and "東向西" not in text):
            dirs.append("E")
        if any(k in text for k in ("西行", "往西", "東向西", "東往西")) or ("西向" in text and "西向東" not in text):
            dirs.append("W")
        return dirs

    single_dirs = _parse_single(direct) or _parse_single(address)
    if len(single_dirs) == 1:
        d = single_dirs[0]
        if is_freeway_5 and d == "N":
            return False, [325.0, 0.0]
        if is_freeway_5 and d == "S":
            return False, [140.0, 180.0]
        mapping = {"N": [0.0], "E": [90.0], "S": [180.0], "W": [270.0]}
        return False, mapping[d]

    if any(k in combined for k in ("南北雙向", "南北向", "往南北")) or set(single_dirs) == {"N", "S"}:
        return True, [0.0, 180.0]
    if any(k in combined for k in ("東西雙向", "東西向", "往東西")) or set(single_dirs) == {"E", "W"}:
        return True, [90.0, 270.0]
    return True, []


def _is_class_compatible(camera: dict, edge: DirectedEdge) -> bool:
    address = str(camera.get("address", ""))
    city = str(camera.get("city", ""))
    hw = edge.highway
    ramp = is_ramp_camera(address)
    surface = is_surface_or_intersection_camera(address)
    freeway = is_freeway_camera(address, city)

    if ramp:
        return hw.endswith("_link")
    if surface:
        if hw in ("motorway", "motorway_link"):
            return False
        if "平面" in address and edge.is_bridge:
            return False
        return True
    if freeway:
        return hw in ("motorway", "trunk", "motorway_link")
    if "高架" in address and not edge.is_bridge and hw not in ("motorway", "trunk"):
        return False
    return True


def _score_candidate(
    camera: dict,
    edge: DirectedEdge,
    snap_dist_m: float,
    target_bearings: list[float],
) -> float | None:
    """計算候選有向路段的貼點評分；若方向不符回傳 None。"""
    if target_bearings:
        min_ang = min(angle_diff(edge.bearing, tb) for tb in target_bearings)
        if min_ang > 70.0:
            return None
    else:
        min_ang = 0.0

    address = str(camera.get("address", ""))
    city = str(camera.get("city", ""))
    score = 100.0 - snap_dist_m * 1.8 - min_ang * 0.3

    # 道路等級加權
    if is_ramp_camera(address):
        score += 40.0 if edge.highway.endswith("_link") else -40.0
    elif is_freeway_camera(address, city):
        if edge.highway == "motorway":
            score += 40.0
        elif edge.highway == "trunk":
            score += 20.0
    elif is_elevated_camera(address):
        if edge.is_bridge:
            score += 35.0
        if edge.highway in ("trunk", "motorway"):
            score += 25.0
    elif is_surface_or_intersection_camera(address):
        if not edge.is_bridge:
            score += 25.0
        if edge.highway in ("primary", "secondary", "tertiary", "residential"):
            score += 20.0

    # 道路名稱與編號比對加權
    tokens = extract_road_tokens(address)
    edge_ref_norm = normalize_road_text(edge.ref)
    edge_name_norm = normalize_road_text(edge.name)
    for tok in tokens:
        if tok and (tok in edge_ref_norm or tok in edge_name_norm or (edge_ref_norm and edge_ref_norm in tok)):
            score += 45.0
            break

    return score


def _road_identifier_match(edge_a: DirectedEdge, edge_b: DirectedEdge) -> bool:
    ref_a = normalize_road_text(edge_a.ref)
    ref_b = normalize_road_text(edge_b.ref)
    if ref_a and ref_b and ref_a == ref_b:
        return True
    name_a = normalize_road_text(edge_a.name)
    name_b = normalize_road_text(edge_b.name)
    if name_a and name_b and name_a == name_b:
        return True
    return False


def trace_upstream_path(
    graph: RoadGraph,
    snapped_edge: DirectedEdge,
    proj_lat: float,
    proj_lng: float,
    target_length_m: float,
) -> tuple[list[tuple[float, float]], float]:
    """
    從貼點 (proj_lat, proj_lng) 沿有向道路往上游回溯至 target_length_m。
    回傳 (由上游往測速點排列的座標點列, 實際回溯公尺數)。
    """
    # points_rev 由測速點往上游收集，最後再反轉
    points_rev: list[tuple[float, float]] = [(proj_lat, proj_lng)]
    accumulated = 0.0

    first_seg_len = distance_meters(snapped_edge.u_lat, snapped_edge.u_lng, proj_lat, proj_lng)
    if first_seg_len >= target_length_m and first_seg_len > 0:
        ratio = target_length_m / first_seg_len
        interp_lat = proj_lat + ratio * (snapped_edge.u_lat - proj_lat)
        interp_lng = proj_lng + ratio * (snapped_edge.u_lng - proj_lng)
        points_rev.append((interp_lat, interp_lng))
        points_rev.reverse()
        return points_rev, target_length_m

    if first_seg_len > 0.05:
        points_rev.append((snapped_edge.u_lat, snapped_edge.u_lng))
        accumulated += first_seg_len

    curr_edge = snapped_edge
    visited_nodes: set[int] = {snapped_edge.v, snapped_edge.u}

    while accumulated < target_length_m:
        curr_node = curr_edge.u
        incoming = graph.incoming_by_node.get(curr_node, [])
        valid_candidates: list[tuple[tuple[int, int, float], DirectedEdge]] = []
        for inc in incoming:
            if inc.u == curr_edge.v:
                continue  # 不可原地迴轉
            if inc.u in visited_nodes:
                continue
            turn_angle = angle_diff(inc.bearing, curr_edge.bearing)
            if turn_angle >= 140.0:
                continue  # 不可銳角迴轉
            same_id = 1 if _road_identifier_match(inc, snapped_edge) or _road_identifier_match(inc, curr_edge) else 0
            same_class = 1 if inc.highway == curr_edge.highway and inc.is_bridge == curr_edge.is_bridge else 0
            # 優先選同 ref/name 的上游路段，其次同等級，再其次轉角最小者
            sort_key = (-same_id, -same_class, turn_angle)
            valid_candidates.append((sort_key, inc))

        if not valid_candidates:
            break

        valid_candidates.sort(key=lambda item: item[0])
        chosen = valid_candidates[0][1]
        remaining = target_length_m - accumulated

        if chosen.length_m >= remaining and chosen.length_m > 0:
            ratio = remaining / chosen.length_m
            interp_lat = chosen.v_lat + ratio * (chosen.u_lat - chosen.v_lat)
            interp_lng = chosen.v_lng + ratio * (chosen.u_lng - chosen.v_lng)
            points_rev.append((interp_lat, interp_lng))
            accumulated = target_length_m
            break
        else:
            points_rev.append((chosen.u_lat, chosen.u_lng))
            accumulated += chosen.length_m
            visited_nodes.add(chosen.u)
            curr_edge = chosen

    points_rev.reverse()
    return points_rev, accumulated


def _build_path_entry(
    camera_key: str,
    graph: RoadGraph,
    edge: DirectedEdge,
    proj_lat: float,
    proj_lng: float,
    snap_dist_m: float,
    target_len_m: int,
) -> tuple[dict | None, str | None]:
    raw_points, actual_len_m = trace_upstream_path(graph, edge, proj_lat, proj_lng, float(target_len_m))
    if actual_len_m < MIN_UPSTREAM_LENGTH_M or len(raw_points) < 2:
        return None, "TOO_SHORT"
    simplified = simplify_douglas_peucker(raw_points, DP_TOLERANCE_M)
    road_ref = edge.ref or edge.name or edge.highway
    return (
        {
            "cameraKey": camera_key,
            "travelBearing": int(round(edge.bearing)) % 360,
            "roadClass": edge.highway,
            "roadRef": road_ref,
            "isBridge": bool(edge.is_bridge),
            "lengthM": int(round(actual_len_m)),
            "snapDistM": round(snap_dist_m, 1),
            "poly": encode_polyline(simplified),
        },
        None,
    )


def match_camera_to_paths(camera: dict, graph: RoadGraph) -> tuple[list[dict], str | None]:
    lat = float(camera["lat"])
    lng = float(camera["lng"])
    address = str(camera.get("address", ""))
    direct = str(camera.get("direct", ""))
    limit = int(camera.get("limit", 60))
    camera_key = str(camera.get("cameraKey") or camera.get("id") or "")
    if not camera_key.startswith("C-"):
        camera_key = compute_camera_key(lat, lng, direct, limit)

    nearby_edges = graph.query_nearby_edges(lat, lng)
    within_40m: list[tuple[DirectedEdge, float, float, float]] = []
    for edge in nearby_edges:
        proj_lat, proj_lng, dist_m, _ = project_point_to_segment(
            lat, lng, edge.u_lat, edge.u_lng, edge.v_lat, edge.v_lng
        )
        if dist_m <= MAX_SNAP_DIST_M:
            within_40m.append((edge, proj_lat, proj_lng, dist_m))

    if not within_40m:
        return [], "NO_ROAD_WITHIN_40M"

    class_matched = [item for item in within_40m if _is_class_compatible(camera, item[0])]
    if not class_matched:
        return [], "CLASS_MISMATCH"

    is_bidir, target_bearings = parse_camera_target_bearings(address, direct)
    target_len_m = target_approach_length_m(camera)

    if not is_bidir:
        scored: list[tuple[float, DirectedEdge, float, float, float]] = []
        for edge, proj_lat, proj_lng, dist_m in class_matched:
            sc = _score_candidate(camera, edge, dist_m, target_bearings)
            if sc is not None:
                scored.append((sc, edge, proj_lat, proj_lng, dist_m))
        if not scored:
            return [], "DIRECTION_AMBIGUOUS"
        scored.sort(key=lambda x: x[0], reverse=True)
        for _, edge, proj_lat, proj_lng, dist_m in scored:
            entry, err = _build_path_entry(camera_key, graph, edge, proj_lat, proj_lng, dist_m, target_len_m)
            if entry is not None:
                return [entry], None
        return [], "TOO_SHORT"

    # 雙向或方向不明：兩個行車方向各產生一條
    paths: list[dict] = []
    if len(target_bearings) == 2:
        dir_groups = [[target_bearings[0]], [target_bearings[1]]]
    else:
        # 先找出最佳的一條，再找其反向 (bearing + 180)
        all_scored: list[tuple[float, DirectedEdge, float, float, float]] = []
        for edge, proj_lat, proj_lng, dist_m in class_matched:
            sc = _score_candidate(camera, edge, dist_m, [])
            if sc is not None:
                all_scored.append((sc, edge, proj_lat, proj_lng, dist_m))
        if not all_scored:
            return [], "DIRECTION_AMBIGUOUS"
        all_scored.sort(key=lambda x: x[0], reverse=True)
        primary_bearing = all_scored[0][1].bearing
        opposite_bearing = (primary_bearing + 180.0) % 360.0
        dir_groups = [[primary_bearing], [opposite_bearing]]

    last_err = "DIRECTION_AMBIGUOUS"
    for tb_list in dir_groups:
        scored_dir: list[tuple[float, DirectedEdge, float, float, float]] = []
        for edge, proj_lat, proj_lng, dist_m in class_matched:
            sc = _score_candidate(camera, edge, dist_m, tb_list)
            if sc is not None:
                scored_dir.append((sc, edge, proj_lat, proj_lng, dist_m))
        scored_dir.sort(key=lambda x: x[0], reverse=True)
        for _, edge, proj_lat, proj_lng, dist_m in scored_dir:
            entry, err = _build_path_entry(camera_key, graph, edge, proj_lat, proj_lng, dist_m, target_len_m)
            if entry is not None:
                paths.append(entry)
                break
            if err:
                last_err = err

    if not paths:
        return [], last_err
    return paths, None


def validate_approach_paths_schema(data: dict) -> None:
    """驗證輸出資料是否完全符合 HANDOFF-2 第 12.3 節資料契約。"""
    required_top = {
        "schema": int,
        "builtAt": str,
        "osmTimestamp": str,
        "cameraDataVersion": str,
        "license": str,
        "licenseUrl": str,
        "attribution": str,
        "paths": list,
        "unmatched": list,
    }
    for key, expected_type in required_top.items():
        if key not in data:
            raise ValueError(f"Missing top-level field: {key}")
        if not isinstance(data[key], expected_type):
            raise TypeError(f"Field {key} expected {expected_type}, got {type(data[key])}")

    if data["schema"] != 1:
        raise ValueError(f"Unsupported schema version: {data['schema']}")
    if data["license"] != "ODbL-1.0":
        raise ValueError(f"Unexpected license: {data['license']}")

    for idx, p in enumerate(data["paths"]):
        for k, t in (
            ("cameraKey", str),
            ("travelBearing", int),
            ("roadClass", str),
            ("roadRef", str),
            ("isBridge", bool),
            ("lengthM", int),
            ("snapDistM", (int, float)),
            ("poly", str),
        ):
            if k not in p or not isinstance(p[k], t):
                raise ValueError(f"Invalid path[{idx}] field {k}: {p}")
        if not re.match(r"^C-[0-9a-f]{8}$", p["cameraKey"]):
            raise ValueError(f"Invalid cameraKey in path[{idx}]: {p['cameraKey']}")
        if not (0 <= p["travelBearing"] < 360):
            raise ValueError(f"Invalid travelBearing in path[{idx}]: {p['travelBearing']}")
        pts = decode_polyline(p["poly"])
        if len(pts) < 2:
            raise ValueError(f"Decoded polyline has fewer than 2 points in path[{idx}]")

    for idx, u in enumerate(data["unmatched"]):
        if "cameraKey" not in u or "reason" not in u:
            raise ValueError(f"Invalid unmatched[{idx}]: {u}")
        if u["reason"] not in UNMATCHED_REASONS:
            raise ValueError(f"Unexpected unmatched reason: {u['reason']}")


def build_approach_paths(
    osm_path: Path,
    cameras: list[dict],
    camera_data_version: str,
    built_at: str | None = None,
) -> dict:
    graph = load_osm_road_graph(osm_path)
    if built_at is None:
        tz_tw = datetime.timezone(datetime.timedelta(hours=8))
        built_at = datetime.datetime.now(tz_tw).strftime("%Y/%m/%d %H:%M")

    all_paths: list[dict] = []
    unmatched: list[dict] = []

    for cam in cameras:
        paths, err = match_camera_to_paths(cam, graph)
        if paths:
            all_paths.extend(paths)
        else:
            key = str(cam.get("cameraKey") or cam.get("id") or "")
            if not key.startswith("C-"):
                key = compute_camera_key(
                    float(cam["lat"]),
                    float(cam["lng"]),
                    str(cam.get("direct", "")),
                    int(cam.get("limit", 60)),
                )
            unmatched.append({"cameraKey": key, "reason": err or "NO_ROAD_WITHIN_40M"})

    output = {
        "schema": 1,
        "builtAt": built_at,
        "osmTimestamp": graph.osm_timestamp,
        "cameraDataVersion": camera_data_version,
        "license": "ODbL-1.0",
        "licenseUrl": "https://opendatacommons.org/licenses/odbl/1-0/",
        "attribution": "© OpenStreetMap contributors",
        "paths": all_paths,
        "unmatched": unmatched,
    }
    validate_approach_paths_schema(output)
    return output


def format_approach_paths_report(data: dict, cameras: list[dict]) -> str:
    cam_by_key: dict[str, dict] = {}
    for c in cameras:
        key = str(c.get("cameraKey") or c.get("id") or "")
        if not key.startswith("C-"):
            key = compute_camera_key(
                float(c["lat"]),
                float(c["lng"]),
                str(c.get("direct", "")),
                int(c.get("limit", 60)),
            )
        cam_by_key[key] = c

    matched_keys = {p["cameraKey"] for p in data["paths"]}
    lines = [
        "# OpenStreetMap 測速點接近路段建檔報告",
        "",
        f"- **建檔時間**: `{data['builtAt']}`",
        f"- **OSM 圖資時間戳**: `{data['osmTimestamp']}`",
        f"- **測速圖資版本**: `{data['cameraDataVersion']}`",
        f"- **總測速點數**: {len(cam_by_key)}",
        f"- **成功貼點數**: {len(matched_keys)}",
        f"- **總產出接近路段數**: {len(data['paths'])}",
        f"- **未匹配點數**: {len(data['unmatched'])}",
        "",
        "## 各類型貼點成功率",
        "",
        "| 類型 | 總數 | 成功數 | 成功率 |",
        "|---|---:|---:|---:|",
    ]

    for cam_type in ("FIXED", "INTERVAL", "TECH", "HOTSPOT"):
        keys_of_type = [k for k, c in cam_by_key.items() if c.get("type", "FIXED") == cam_type]
        if not keys_of_type:
            continue
        ok_cnt = sum(1 for k in keys_of_type if k in matched_keys)
        rate = (ok_cnt / len(keys_of_type)) * 100.0
        lines.append(f"| `{cam_type}` | {len(keys_of_type)} | {ok_cnt} | {rate:.1f}% |")

    lines.extend(["", "## 未匹配明細 (`unmatched`)", ""])
    if not data["unmatched"]:
        lines.append("無未匹配測速點。")
    else:
        lines.append("| cameraKey | 原因 | 類型 | 地址 |")
        lines.append("|---|---|---|---|")
        for u in data["unmatched"]:
            c = cam_by_key.get(u["cameraKey"], {})
            lines.append(
                f"| `{u['cameraKey']}` | `{u['reason']}` | `{c.get('type', '')}` | {c.get('address', '')} |"
            )
    return "\n".join(lines) + "\n"


def main() -> int:
    parser = argparse.ArgumentParser(description="建立 OpenStreetMap 測速點接近路段圖資")
    parser.add_argument("--osm", required=True, type=Path, help="OSM 檔案路徑 (.osm 或 .osm.pbf)")
    parser.add_argument(
        "--cameras",
        default=ROOT_DIR / "cloud_data" / "taiwan_cameras_latest.json",
        type=Path,
        help="測速點 JSON 檔案路徑",
    )
    parser.add_argument(
        "--manifest",
        default=ROOT_DIR / "cloud_data" / "manifest.json",
        type=Path,
        help="manifest.json 路徑",
    )
    parser.add_argument(
        "--output",
        default=ROOT_DIR / "cloud_data" / "camera_approach_paths.json",
        type=Path,
        help="輸出 JSON 路徑",
    )
    parser.add_argument(
        "--report",
        default=ROOT_DIR / "cloud_data" / "approach_paths_report.md",
        type=Path,
        help="輸出品質報告路徑",
    )
    parser.add_argument(
        "--min-fixed-rate",
        default=0.85,
        type=float,
        help="FIXED 固定測速最低貼點成功率門檻 (預設 0.85)",
    )
    args = parser.parse_args()

    cam_doc = json.loads(args.cameras.read_text(encoding="utf-8"))
    cameras = cam_doc.get("cameras", [])
    version = cam_doc.get("updatedAt", "")
    if args.manifest.is_file():
        manifest_doc = json.loads(args.manifest.read_text(encoding="utf-8"))
        version = manifest_doc.get("version", version)

    result = build_approach_paths(args.osm, cameras, camera_data_version=version)
    report_md = format_approach_paths_report(result, cameras)
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(report_md, encoding="utf-8")

    fixed_cams = [c for c in cameras if c.get("type", "FIXED") == "FIXED"]
    if fixed_cams:
        matched_keys = {p["cameraKey"] for p in result["paths"]}
        fixed_ok = sum(
            1
            for c in fixed_cams
            if (c.get("cameraKey") or c.get("id")) in matched_keys
        )
        rate = fixed_ok / len(fixed_cams)
        if rate < args.min_fixed_rate:
            print(
                f"錯誤：固定測速貼點成功率 {rate:.1%} 低於門檻 {args.min_fixed_rate:.1%}，保留舊檔不覆蓋。",
                file=sys.stderr,
            )
            return 1

    json_bytes = json.dumps(result, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
    if len(json_bytes) > MAX_FILE_SIZE_BYTES:
        print(
            f"錯誤：產出檔案大小 {len(json_bytes):,} bytes 超過 3 MB 上限，保留舊檔不覆蓋。",
            file=sys.stderr,
        )
        return 1

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(json_bytes)
    print(
        f"✅ 接近路段建檔完成：{len(result['paths'])} 條路段，"
        f"未匹配 {len(result['unmatched'])} 支，檔案大小 {len(json_bytes):,} bytes"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
