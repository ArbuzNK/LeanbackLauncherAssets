#!/usr/bin/env python3
"""Generate catalog.json from Google Play TV storefront plus curated TV banners.

Google Play's public storefront does not expose a reliable public tvBanner URL.
True TV banners are supplied separately in tv_banners.json; icons are never
silently relabelled as banners.
"""
from __future__ import annotations

import html
import json
import os
import re
import sys
import time
from datetime import datetime, timezone
from html.parser import HTMLParser
from pathlib import Path
from urllib.error import HTTPError, URLError
from urllib.parse import urlencode
from urllib.request import Request, urlopen

ROOT = "https://play.google.com"
STOREFRONT = ROOT + "/store/apps?" + urlencode({
    "device": "tv", "hl": "ru_RU", "gl": "US"
})
OUTPUT = Path("catalog.json")
BANNERS_FILE = Path("tv_banners.json")
MAX_APPS = 60
TIMEOUT = 25
USER_AGENT = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)
PACKAGE_PATTERN = re.compile(
    r"/store/apps/details\?[^\"'<> ]*?id=([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)"
)
ALLOWED_BANNER_PREFIXES = (
    "https://raw.githubusercontent.com/ArbuzNK/LeanbackLauncherAssets/",
    "https://play-lh.googleusercontent.com/",
)

def get_page(url: str) -> str:
    error = None
    for attempt in range(3):
        try:
            request = Request(url, headers={
                "User-Agent": USER_AGENT,
                "Accept": "text/html,application/xhtml+xml",
                "Accept-Language": "en-US,en;q=0.9",
            })
            with urlopen(request, timeout=TIMEOUT) as response:
                charset = response.headers.get_content_charset() or "utf-8"
                return response.read().decode(charset, errors="replace")
        except (HTTPError, URLError, TimeoutError, OSError) as exc:
            error = exc
            if attempt < 2:
                time.sleep(2 ** attempt)
    raise RuntimeError(f"Request failed for {url}: {error}")

class MetadataParser(HTMLParser):
    def __init__(self):
        super().__init__()
        self.metadata = {}
        self.title_parts = []
        self.in_title = False

    def handle_starttag(self, tag, attrs):
        attrs = {key.lower(): value or "" for key, value in attrs}
        if tag.lower() == "meta":
            key = attrs.get("property") or attrs.get("name") or attrs.get("itemprop")
            value = attrs.get("content")
            if key and value:
                self.metadata[key.lower()] = html.unescape(value)
        elif tag.lower() == "title":
            self.in_title = True

    def handle_endtag(self, tag):
        if tag.lower() == "title":
            self.in_title = False

    def handle_data(self, data):
        if self.in_title:
            self.title_parts.append(data)

def normalize_page(source: str) -> str:
    return (html.unescape(source).replace(r"\/", "/")
            .replace(r"\u003d", "=").replace(r"\u0026", "&")
            .replace(r"\u003f", "?"))

def discover_packages(source: str) -> list[str]:
    packages, seen = [], set()
    for match in PACKAGE_PATTERN.finditer(normalize_page(source)):
        package = match.group(1)
        if package not in seen:
            seen.add(package)
            packages.append(package)
        if len(packages) >= MAX_APPS:
            break
    return packages

def clean(value: str) -> str:
    return re.sub(r"\s+", " ", html.unescape(value)).strip()

def load_banner_map() -> dict[str, str]:
    if not BANNERS_FILE.is_file():
        print("INFO: tv_banners.json missing; generating icon-only catalog.")
        return {}
    raw = json.loads(BANNERS_FILE.read_text(encoding="utf-8"))
    if not isinstance(raw, dict):
        raise RuntimeError("tv_banners.json must map package names to banner URLs")
    result = {}
    for package, url in raw.items():
        if isinstance(package, str) and isinstance(url, str):
            url = url.strip()
            if url.startswith(ALLOWED_BANNER_PREFIXES):
                result[package.strip()] = url
            else:
                print(f"WARN: ignored untrusted banner URL for {package}", file=sys.stderr)
    return result

def get_app(package: str, banner_map: dict[str, str]):
    url = ROOT + "/store/apps/details?" + urlencode({
        "id": package, "hl": "en_US", "gl": "US"
    })
    parser = MetadataParser()
    try:
        parser.feed(get_page(url))
    except Exception as exc:
        print(f"WARN: {package}: {exc}", file=sys.stderr)
        return None
    meta = parser.metadata
    title = clean(meta.get("og:title", ""))
    if not title:
        title = clean("".join(parser.title_parts)).split(" - ")[0]
    icon = meta.get("og:image", "")
    description = clean(meta.get("og:description", ""))
    if not title or not icon:
        print(f"WARN: incomplete metadata for {package}; skipped", file=sys.stderr)
        return None
    app = {"packageName": package, "title": title, "iconUrl": icon, "playUrl": url}
    if description:
        app["description"] = description
    if package in banner_map:
        app["bannerUrl"] = banner_map[package]
    return app

def main() -> int:
    banner_map = load_banner_map()
    print(f"Loading TV storefront: {STOREFRONT}")
    packages = discover_packages(get_page(STOREFRONT))
    if not packages:
        raise RuntimeError("No TV app links found; existing catalog.json was preserved.")
    print(f"Found {len(packages)} apps; curated TV banners: {len(banner_map)}.")
    apps = []
    for index, package in enumerate(packages, start=1):
        print(f"[{index}/{len(packages)}] {package}")
        app = get_app(package, banner_map)
        if app:
            apps.append(app)
        time.sleep(0.35)
    if not apps:
        raise RuntimeError("No usable app metadata; existing catalog.json was preserved.")
    catalog = {
        "schemaVersion": 1,
        "generatedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "source": "Google Play", "device": "tv", "country": "US", "apps": apps,
    }
    temp_file = OUTPUT.with_suffix(".json.tmp")
    temp_file.write_text(json.dumps(catalog, ensure_ascii=False, indent=2) + "\n",
                         encoding="utf-8")
    os.replace(temp_file, OUTPUT)
    print(f"Saved {len(apps)} apps to {OUTPUT}")
    return 0

if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
