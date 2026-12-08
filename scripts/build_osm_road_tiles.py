#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
M4：OpenStreetMap 0.1° 離線幹道瓦片切片器（ODbL 1.0 獨立層）
==========================================================
- 僅過濾 tertiary 以上車用幹道（motorway / trunk / primary / secondary / tertiary 及 _link）。
- 依 0.1° 經緯度網格切片並 gzip 壓縮輸出至 `osm_tiles/<lat_idx>_<lng_idx>.json.gz`。
- 嚴格遵守規則：僅保留明確標註的數字 `maxspeed`；未標註則為 None（絕不猜測預設速限）。
- 嚴格遵守 ODbL 1.0：瓦片獨立存放並於 manifest 標示 `© OpenStreetMap contributors (ODbL 1.0)`。
"""

from __future__ import annotations

import argparse
from collections import defaultdict
import datetime
import gzip
import json
import math
from pathlib import Path
import re
import xml.etree.ElementTree as ET

TILE_DEG = 0.1
TERTIARY_PLUS_HIGHWAYS = {
    "motorway",
    "trunk",
    "primary",
    "secondary",
    "tertiary",
    "motorway_link",
    "trunk_link",
    "primary_link",
    "secondary_link",
    "tertiary_link",
}


def tile_key(lat: float, lng: float) -> str:
    lat_idx = int(math.floor(lat / TILE_DEG))
    lng_idx = int(math.floor(lng / TILE_DEG))
    return f"{lat_idx}_{lng_idx}"


def parse_maxspeed_kmh(raw: str | None) -> int | None:
    if not raw:
        return None
    m = re.search(r"(\d{2,3})", raw.strip())
    if not m:
        return None
    val = int(m.group(1))
    return val if 15 <= val <= 130 else None


def infer_osm_road_level(tags: dict[str, str]) -> str:
    tunnel = tags.get("tunnel", "").lower()
    if tunnel in ("yes", "building_passage"):
        return "tunnel"
    bridge = tags.get("bridge", "").lower()
    layer_str = tags.get("layer", "0")
    try:
        layer = int(layer_str)
    except ValueError:
        layer = 0
    highway = tags.get("highway", "")
    if bridge in ("yes", "viaduct") or layer > 0:
        return "elevated"
    if highway in ("motorway", "motorway_link"):
        return "elevated" if layer >= 0 else "ground"
    return "ground"


def encode_polyline(points: list[tuple[float, float]]) -> str:
    result: list[str] = []
    prev_lat = 0
    prev_lng = 0
    for lat, lng in points:
        lat_e5 = int(round(lat * 1e5))
        lng_e5 = int(round(lng * 1e5))
        for val in (lat_e5 - prev_lat, lng_e5 - prev_lng):
            v = ~(val << 1) if val < 0 else (val << 1)
            while v >= 0x20:
                result.append(chr((0x20 | (v & 0x1F)) + 63))
                v >>= 5
            result.append(chr(v + 63))
        prev_lat = lat_e5
        prev_lng = lng_e5
    return "".join(result)


def parse_osm_xml_ways(osm_path: Path, highways: set[str] = TERTIARY_PLUS_HIGHWAYS) -> list[dict]:
    nodes: dict[str, tuple[float, float]] = {}
    ways: list[dict] = []

    tree = ET.parse(osm_path)
    root = tree.getroot()
    for elem in root:
        if elem.tag == "node":
            nid = elem.attrib.get("id")
            lat = elem.attrib.get("lat")
            lon = elem.attrib.get("lon")
            if nid and lat and lon:
                nodes[nid] = (float(lat), float(lon))
        elif elem.tag == "way":
            tags: dict[str, str] = {}
            nds: list[str] = []
            for child in elem:
                if child.tag == "nd" and "ref" in child.attrib:
                    nds.append(child.attrib["ref"])
                elif child.tag == "tag" and "k" in child.attrib and "v" in child.attrib:
                    tags[child.attrib["k"]] = child.attrib["v"]
            hw = tags.get("highway", "")
            if hw not in highways:
                continue
            pts = [nodes[r] for r in nds if r in nodes]
            if len(pts) < 2:
                continue
            ways.append({
                "hw": hw,
                "lvl": infer_osm_road_level(tags),
                "spd": parse_maxspeed_kmh(tags.get("maxspeed")),
                "ow": tags.get("oneway", "").lower() in ("yes", "true", "1") or hw in ("motorway", "motorway_link"),
                "poly": encode_polyline(pts),
                "pts": pts,
            })
    return ways


def build_tiles_from_ways(ways: list[dict], output_dir: Path) -> dict:
    output_dir.mkdir(parents=True, exist_ok=True)
    buckets: dict[str, list[dict]] = defaultdict(list)

    for w in ways:
        tile_keys_seen = {tile_key(lat, lng) for lat, lng in w["pts"]}
        compact = {
            "hw": w["hw"],
            "lvl": w["lvl"],
            "spd": w["spd"],
            "ow": w["ow"],
            "poly": w["poly"],
        }
        for tk in tile_keys_seen:
            buckets[tk].append(compact)

    total_gz_bytes = 0
    for tk, segs in buckets.items():
        payload = json.dumps({"tile": tk, "segments": segs}, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        gz_path = output_dir / f"{tk}.json.gz"
        gz_bytes = gzip.compress(payload, compresslevel=9)
        gz_path.write_bytes(gz_bytes)
        total_gz_bytes += len(gz_bytes)

    manifest = {
        "schemaVersion": 1,
        "generatedAt": datetime.datetime.now(datetime.timezone.utc).isoformat(),
        "attribution": "© OpenStreetMap contributors (ODbL 1.0)",
        "tileDeg": TILE_DEG,
        "tileCount": len(buckets),
        "wayCount": len(ways),
        "totalGzipBytes": total_gz_bytes,
    }
    (output_dir / "osm_tiles_manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    return manifest


def main() -> int:
    parser = argparse.ArgumentParser(description="Build 0.1° gzipped OSM tertiary+ road tiles.")
    parser.add_argument("--input", required=True, type=Path, help="Input .osm XML file")
    parser.add_argument("--output-dir", required=True, type=Path, help="Output directory for .json.gz tiles")
    args = parser.parse_args()

    ways = parse_osm_xml_ways(args.input)
    manifest = build_tiles_from_ways(ways, args.output_dir)
    print(f"Built {manifest['tileCount']} tiles ({manifest['wayCount']} ways, {manifest['totalGzipBytes']} bytes gzip)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
