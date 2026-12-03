#!/usr/bin/env python3
"""Build a compact offline merchant catalogue from a Krasnoyarsk Krai Overpass JSON extract.

Input must already be filtered to OSM administrative relation 190090
(Krasnoyarsk Krai) and contain named shop/amenity/healthcare/transport objects.
Only merchant names, aliases and category tags are retained; coordinates and
full geometries are deliberately discarded.

Example:
  python3 tools/build_krasnoyarsk_osm_merchant_catalog.py \
    --input krasnoyarsk-krai-overpass.json \
    --base app/src/main/assets/merchant_catalog.json \
    --output app/src/main/assets/merchant_catalog.json
"""

from __future__ import annotations

import argparse
import json
import re
import unicodedata
from pathlib import Path
from typing import Any


def normalize(value: str) -> str:
    value = unicodedata.normalize("NFKC", value.lower().replace("ё", "е"))
    return re.sub(r"\\s+", " ", re.sub(r"[^\\w]+", " ", value, flags=re.UNICODE)).strip()


def category_for(tags: dict[str, str]) -> str | None:
    shop = tags.get("shop", "").lower()
    amenity = tags.get("amenity", "").lower()
    healthcare = tags.get("healthcare", "").lower()
    public_transport = tags.get("public_transport", "").lower()
    highway = tags.get("highway", "").lower()
    railway = tags.get("railway", "").lower()

    if healthcare in {"pharmacy", "clinic", "doctor", "dentist"} or amenity in {"pharmacy", "clinic", "hospital", "doctors", "dentist"}:
        return "Здоровье"
    if amenity == "fuel" or public_transport in {"platform", "station", "stop_position"} or highway == "bus_stop" or railway in {"tram_stop", "station", "halt"}:
        return "Транспорт"
    if amenity in {"cafe", "restaurant", "fast_food", "bar", "pub", "cinema", "theatre"}:
        return "Кафе и развлечения"
    if shop in {"supermarket", "convenience", "grocery", "greengrocer", "bakery", "butcher"}:
        return "Продукты"
    if shop in {"clothes", "shoes", "electronics", "computer", "department_store", "mall", "cosmetics", "sports", "books", "toys"}:
        return "Покупки"
    return None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, help="Overpass JSON filtered to Krasnoyarsk Krai relation 190090")
    parser.add_argument("--base", help="Existing catalogue JSON to merge with")
    parser.add_argument("--output", required=True, help="Output catalogue JSON path")
    args = parser.parse_args()

    base: dict[str, Any] = {"catalogVersion": 1, "entries": []}
    if args.base and Path(args.base).exists():
        base = json.loads(Path(args.base).read_text(encoding="utf-8"))

    grouped: dict[str, dict[str, Any]] = {}
    for entry in base.get("entries", []):
        key = normalize(entry.get("canonicalName", ""))
        if key:
            grouped[key] = dict(entry)

    payload = json.loads(Path(args.input).read_text(encoding="utf-8"))
    for element in payload.get("elements", []):
        tags = element.get("tags") or {}
        category = category_for(tags)
        if not category:
            continue
        name = (tags.get("brand") or tags.get("name") or tags.get("operator") or "").strip()
        if not name:
            continue
        aliases = {
            value.strip()
            for value in (tags.get("name"), tags.get("brand"), tags.get("operator"), tags.get("short_name"))
            if value and value.strip()
        }
        key = normalize(name)
        current = grouped.get(key)
        if current:
            aliases.update(current.get("aliases", []))
        grouped[key] = {
            "canonicalName": current.get("canonicalName", name) if current else name,
            "categoryName": current.get("categoryName", category) if current else category,
            "aliases": sorted(aliases, key=str.casefold),
            "regionCode": "RU-KYA",
        }

    output = {
        "catalogVersion": int(base.get("catalogVersion", 1)) + 1,
        "updatedAt": "generated-from-local-overpass-extract",
        "description": "Offline merchant catalogue including Krasnoyarsk Krai OSM brand aliases.",
        "license": "ODbL-1.0",
        "attribution": "© OpenStreetMap contributors — https://www.openstreetmap.org/copyright",
        "sourceRelation": 190090,
        "entries": sorted(grouped.values(), key=lambda row: row["canonicalName"].casefold()),
    }
    Path(args.output).parent.mkdir(parents=True, exist_ok=True)
    Path(args.output).write_text(json.dumps(output, ensure_ascii=False, indent=2) + "\\n", encoding="utf-8")


if __name__ == "__main__":
    main()
