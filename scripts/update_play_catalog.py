#!/usr/bin/env python3
"""Generate a Google Play TV catalog with wide artwork."""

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
from urllib.parse import urlencode, urlparse
from urllib.request import Request, urlopen


ROOT = "https://play.google.com"

STOREFRONT = ROOT + "/store/apps?" + urlencode({
    "device": "tv",
    "hl": "en_US",
    "gl": "US",
})

OUTPUT = Path("catalog.json")
BANNERS_FILE = Path("tv_banners.json")

MAX_APPS = 60
TIMEOUT = 25
REQUEST_DELAY = 0.35

USER_AGENT = (
    "Mozilla/5.0 (X11; Linux x86_64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

PACKAGE_PATTERN = re.compile(
    r"/store/apps/details\?[^\"'<> ]*?id="
    r"([A-Za-z0-9_]+(?:\.[A-Za-z0-9_]+)+)"
)

BANNER_LABELS = (
    "tv banner",
    "android tv banner",
    "feature graphic",
    "featured graphic",
    "баннер приложения",
    "рекламная графика",
)

ALLOWED_HOSTS = {
    "play-lh.googleusercontent.com",
    "lh3.googleusercontent.com",
    "raw.githubusercontent.com",
}


def clean(value: str) -> str:
    return re.sub(
        r"\s+", " ", html.unescape(value)
    ).strip()


def normalize_page(source: str) -> str:
    return (
        html.unescape(source)
        .replace(r"\/", "/")
        .replace(r"\u003d", "=")
        .replace(r"\u0026", "&")
        .replace(r"\u003f", "?")
    )


def valid_image_url(url: str) -> bool:
    try:
        parsed = urlparse(url)
        return (
            parsed.scheme == "https"
            and parsed.hostname in ALLOWED_HOSTS
        )
    except ValueError:
        return False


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
                charset = (
                    response.headers.get_content_charset()
                    or "utf-8"
                )
                return response.read().decode(
                    charset, errors="replace"
                )

        except (HTTPError, URLError, TimeoutError, OSError) as exc:
            error = exc
            if attempt < 2:
                time.sleep(2 ** attempt)

    raise RuntimeError(f"Request failed: {url}: {error}")


class MetadataParser(HTMLParser):
    def __init__(self):
        super().__init__()
        self.metadata = {}
        self.title_parts = []
        self.in_title = False
        self.banner_candidates = []

    def handle_starttag(self, tag, attrs):
        attrs = {
            key.lower(): value or ""
            for key, value in attrs
        }

        if tag == "meta":
            key = (
                attrs.get("property")
                or attrs.get("name")
                or attrs.get("itemprop")
            )
            value = attrs.get("content")

            if key and value:
                self.metadata[key.lower()] = html.unescape(value)

        elif tag == "title":
            self.in_title = True

        elif tag == "img":
            label = " ".join((
                attrs.get("alt", ""),
                attrs.get("aria-label", ""),
                attrs.get("title", ""),
            )).lower()

            if not any(word in label for word in BANNER_LABELS):
                return

            url = (
                attrs.get("data-src")
                or attrs.get("src")
                or ""
            ).strip()

            if url.startswith("//"):
                url = "https:" + url

            if valid_image_url(url):
                self.banner_candidates.append(url)

    def handle_endtag(self, tag):
        if tag == "title":
            self.in_title = False

    def handle_data(self, data):
        if self.in_title:
            self.title_parts.append(data)


def discover_packages(source: str) -> list[str]:
    packages = []
    seen = set()

    for match in PACKAGE_PATTERN.finditer(normalize_page(source)):
        package = match.group(1)

        if package in seen:
            continue

        seen.add(package)
        packages.append(package)

        if len(packages) >= MAX_APPS:
            break

    return packages


def load_banner_map() -> dict[str, str]:
    if not BANNERS_FILE.is_file():
        return {}

    raw = json.loads(
        BANNERS_FILE.read_text(encoding="utf-8")
    )

    if not isinstance(raw, dict):
        raise RuntimeError(
            "tv_banners.json must map package names to URLs"
        )

    result = {}

    for package, url in raw.items():
        if not isinstance(package, str) or not isinstance(url, str):
            continue

        url = url.strip()

        if valid_image_url(url):
            result[package.strip()] = url
        else:
            print(
                f"WARN: invalid banner URL for {package}",
                file=sys.stderr,
            )

    return result


def get_app(package: str, banner_map: dict[str, str]):
    url = ROOT + "/store/apps/details?" + urlencode({
        "id": package,
        "hl": "en_US",
        "gl": "US",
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
        title = clean(
            "".join(parser.title_parts)
        ).split(" - ")[0]

    icon = meta.get("og:image", "")
    description = clean(meta.get("og:description", ""))

    if not title:
        print(f"SKIP: no title: {package}")
        return None

    # Curated artwork always has priority.
    banner = banner_map.get(package, "")

    # Never substitute og:image for a TV banner.
    if not banner and parser.banner_candidates:
        banner = parser.banner_candidates[0]

    if not banner or banner == icon:
        print(f"SKIP: no wide artwork: {package}")
        return None

    app = {
        "packageName": package,
        "title": title,
        "iconUrl": icon,
        "bannerUrl": banner,
        "playUrl": url,
    }

    if description:
        app["description"] = description

    print(f"OK: {title} -> {banner}")
    return app


def main() -> int:
    banner_map = load_banner_map()

    print(f"Loading TV storefront: {STOREFRONT}")
    packages = discover_packages(get_page(STOREFRONT))

    if not packages:
        raise RuntimeError(
            "No TV apps found. Existing catalog preserved."
        )

    # Include manually curated apps even if the storefront
    # does not currently show them.
    packages = list(dict.fromkeys([
        *packages,
        *banner_map.keys(),
    ]))

    print(
        f"Found {len(packages)} packages; "
        f"{len(banner_map)} curated banners."
    )

    apps = []

    for index, package in enumerate(packages, start=1):
        print(f"[{index}/{len(packages)}] {package}")

        app = get_app(package, banner_map)

        if app:
            apps.append(app)

        time.sleep(REQUEST_DELAY)

    if not apps:
        raise RuntimeError(
            "No wide artwork found. "
            "Existing catalog.json was preserved. "
            "Add TV banners to tv_banners.json."
        )

    catalog = {
        "schemaVersion": 1,
        "generatedAt": datetime.now(
            timezone.utc
        ).isoformat(timespec="seconds"),
        "source": "Google Play",
        "device": "tv",
        "country": "US",
        "apps": apps,
    }

    temp_file = OUTPUT.with_suffix(".json.tmp")

    temp_file.write_text(
        json.dumps(catalog, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    os.replace(temp_file, OUTPUT)

    print(f"Saved {len(apps)} apps to {OUTPUT}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
