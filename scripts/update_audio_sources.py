#!/usr/bin/env python3
"""
PEGO Daily Audio Sources Health-Checker & Updater.

Fetches public Piped & Invidious instance registries, probes InnerTube clients
and external instances end-to-end (including HTTP 200/206 byte-range verification
on the returned audio URL), ranks healthy endpoints by latency, and writes:
  - config/audio_sources.json (fetched live daily by PEGO via GitHub Raw)
  - app/src/main/assets/audio_sources.json (offline/first-run baseline in APK)

Zero external pip dependencies (Python 3 stdlib only).
"""

from __future__ import annotations

import concurrent.futures
import datetime as dt
import json
import os
import re
import ssl
import time
import urllib.error
import urllib.request
from pathlib import Path
from typing import Any

# Creative Commons / globally available YouTube test video (stable music track)
PROBE_VIDEO_IDS = ["jfKfPfyJRdk", "dQw4w9WgXcQ", "kJQP7kiw5Fk"]
DEFAULT_UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/134.0.0.0 Safari/537.36"
)

# Curated baseline InnerTube clients (updated centrally via this script without APK rebuild)
INNERTUBE_CLIENTS: list[dict[str, Any]] = [
    {
        "name": "ANDROID_VR",
        "client_name": "ANDROID_VR",
        "client_version": "1.61.48",
        "client_id": "28",
        "user_agent": (
            "com.google.android.apps.youtube.vr.oculus/1.61.48 "
            "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
        ),
        "device_make": "Oculus",
        "device_model": "Quest 3",
        "os_name": "Android",
        "os_version": "12L",
        "android_sdk_version": 32,
        "enabled": True,
    },
    {
        "name": "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
        "client_name": "TVHTML5_SIMPLY_EMBEDDED_PLAYER",
        "client_version": "2.0",
        "client_id": "85",
        "user_agent": "Mozilla/5.0 (ChromiumStylePlatform) Cobalt/Version",
        "third_party_embed_url": "https://www.youtube.com/",
        "enabled": True,
    },
    {
        "name": "IOS",
        "client_name": "IOS",
        "client_version": "20.10.4",
        "client_id": "5",
        "user_agent": (
            "com.google.ios.youtube/20.10.4 "
            "(iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"
        ),
        "device_make": "Apple",
        "device_model": "iPhone16,2",
        "os_name": "iPhone",
        "os_version": "18.3.2.22D82",
        "enabled": True,
    },
    {
        "name": "ANDROID_TESTSUITE",
        "client_name": "ANDROID_TESTSUITE",
        "client_version": "1.9",
        "client_id": "30",
        "user_agent": "com.google.android.youtube/1.9 (Linux; U; Android 14) gzip",
        "os_name": "Android",
        "os_version": "14",
        "android_sdk_version": 34,
        "enabled": True,
    },
    {
        "name": "ANDROID",
        "client_name": "ANDROID",
        "client_version": "20.10.38",
        "client_id": "3",
        "user_agent": "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip",
        "os_name": "Android",
        "os_version": "14",
        "android_sdk_version": 34,
        "enabled": True,
    },
]

FALLBACK_PIPED_SEED = [
    ("https://pipedapi.kavin.rocks", "US"),
    ("https://pipedapi.adminforge.de", "DE"),
    ("https://pipedapi.drgns.space", "US"),
    ("https://api.piped.private.coffee", "AT"),
    ("https://pipedapi.ducks.party", "DE"),
    ("https://piped-api.lunar.icu", "DE"),
]

FALLBACK_INVIDIOUS_SEED = [
    ("https://inv.nadeko.net", "CL"),
    ("https://yewtu.be", "DE"),
    ("https://invidious.nerdvpn.de", "UA"),
    ("https://invidious.f5.si", "JP"),
    ("https://inv.perditum.com", "AL"),
]


def http_request(
    url: str,
    method: str = "GET",
    headers: dict[str, str] | None = None,
    data: bytes | None = None,
    timeout: float = 8.0,
) -> tuple[int, bytes]:
    req_headers = {"User-Agent": DEFAULT_UA}
    if headers:
        req_headers.update(headers)
    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    ctx = ssl.create_default_context()
    try:
        with urllib.request.urlopen(req, timeout=timeout, context=ctx) as resp:
            return resp.status, resp.read()
    except urllib.error.HTTPError as e:
        return e.code, b""
    except Exception:
        return 0, b""


def probe_audio_range(url: str, user_agent: str = DEFAULT_UA) -> bool:
    if not url or not url.startswith("http"):
        return False
    status, _ = http_request(
        url,
        headers={"User-Agent": user_agent, "Range": "bytes=0-1"},
        timeout=6.0,
    )
    return status in (200, 206)


def probe_innertube_client(client_cfg: dict[str, Any]) -> dict[str, Any]:
    out = dict(client_cfg)
    t0 = time.monotonic()
    verified = False
    ua = client_cfg.get("user_agent", DEFAULT_UA)

    client_obj: dict[str, Any] = {
        "clientName": client_cfg["client_name"],
        "clientVersion": client_cfg["client_version"],
        "hl": "en",
        "gl": "US",
    }
    for k_src, k_dst in (
        ("device_make", "deviceMake"),
        ("device_model", "deviceModel"),
        ("os_name", "osName"),
        ("os_version", "osVersion"),
        ("android_sdk_version", "androidSdkVersion"),
    ):
        if k_src in client_cfg:
            client_obj[k_dst] = client_cfg[k_src]

    context_obj: dict[str, Any] = {"client": client_obj}
    if "third_party_embed_url" in client_cfg:
        context_obj["thirdParty"] = {"embedUrl": client_cfg["third_party_embed_url"]}

    payload = json.dumps(
        {
            "context": context_obj,
            "videoId": PROBE_VIDEO_IDS[1],
            "contentCheckOk": True,
            "racyCheckOk": True,
        }
    ).encode("utf-8")

    status, body = http_request(
        "https://youtubei.googleapis.com/youtubei/v1/player?prettyPrint=false",
        method="POST",
        headers={
            "Content-Type": "application/json",
            "User-Agent": ua,
            "X-YouTube-Client-Name": str(client_cfg.get("client_id", "3")),
            "X-YouTube-Client-Version": client_cfg["client_version"],
        },
        data=payload,
        timeout=8.0,
    )
    if status == 200 and body:
        try:
            parsed = json.loads(body.decode("utf-8", errors="ignore"))
            sd = parsed.get("streamingData") or {}
            formats = (sd.get("adaptiveFormats") or []) + (sd.get("formats") or [])
            audio_urls = [
                f.get("url")
                for f in formats
                if isinstance(f, dict)
                and f.get("url")
                and str(f.get("mimeType", "")).startswith("audio/")
            ]
            for a_url in audio_urls[:3]:
                if probe_audio_range(a_url, user_agent=ua):
                    verified = True
                    break
        except Exception:
            pass

    latency_ms = int((time.monotonic() - t0) * 1000)
    out["verified"] = verified
    out["latency_ms"] = latency_ms if verified else 9999
    return out


def fetch_piped_candidates() -> list[tuple[str, str]]:
    candidates: dict[str, str] = {}
    for url, region in FALLBACK_PIPED_SEED:
        candidates[url.rstrip("/")] = region

    # Official Piped instances JSON
    status, body = http_request("https://piped-instances.kavin.rocks/", timeout=10.0)
    if status == 200 and body:
        try:
            items = json.loads(body.decode("utf-8", errors="ignore"))
            if isinstance(items, list):
                for item in items:
                    if not isinstance(item, dict):
                        continue
                    api_url = str(item.get("api_url", "")).strip().rstrip("/")
                    if api_url.startswith("https://"):
                        region = str(item.get("locations", "")).strip() or "GL"
                        candidates[api_url] = region[:12]
        except Exception:
            pass

    # Secondary markdown registry on TeamPiped docs
    status2, body2 = http_request(
        "https://raw.githubusercontent.com/TeamPiped/documentation/main/content/docs/public-instances/index.md",
        timeout=10.0,
    )
    if status2 == 200 and body2:
        text = body2.decode("utf-8", errors="ignore")
        for match in re.findall(r"https://[a-zA-Z0-9.-]*piped[a-zA-Z0-9.-]*", text):
            cleaned = match.rstrip("/")
            if "api" in cleaned or "pipedapi" in cleaned:
                candidates.setdefault(cleaned, "GL")

    return list(candidates.items())[:24]


def probe_piped_instance(item: tuple[str, str]) -> dict[str, Any]:
    base_url, region = item
    t0 = time.monotonic()
    verified = False
    api_reachable = False

    status, body = http_request(f"{base_url}/streams/{PROBE_VIDEO_IDS[1]}", timeout=7.0)
    if status == 200 and body:
        api_reachable = True
        try:
            parsed = json.loads(body.decode("utf-8", errors="ignore"))
            streams = parsed.get("audioStreams") or []
            for s in streams[:3]:
                s_url = s.get("url") if isinstance(s, dict) else None
                if s_url and probe_audio_range(s_url):
                    verified = True
                    break
        except Exception:
            pass

    latency_ms = int((time.monotonic() - t0) * 1000)
    return {
        "url": base_url,
        "region": region,
        "verified": verified,
        "api_reachable": api_reachable,
        "latency_ms": latency_ms if (verified or api_reachable) else 9999,
    }


def fetch_invidious_candidates() -> list[tuple[str, str]]:
    candidates: dict[str, str] = {}
    for url, region in FALLBACK_INVIDIOUS_SEED:
        candidates[url.rstrip("/")] = region

    status, body = http_request(
        "https://api.invidious.io/instances.json?sort_by=health", timeout=10.0
    )
    if status == 200 and body:
        try:
            items = json.loads(body.decode("utf-8", errors="ignore"))
            if isinstance(items, list):
                for entry in items:
                    if not isinstance(entry, list) or len(entry) < 2:
                        continue
                    details = entry[1] if isinstance(entry[1], dict) else {}
                    if details.get("type") != "https":
                        continue
                    if details.get("api") is False:
                        continue
                    uri = str(details.get("uri", "")).strip().rstrip("/")
                    if uri.startswith("https://"):
                        region = str(details.get("region", "GL"))[:8]
                        candidates[uri] = region
        except Exception:
            pass

    return list(candidates.items())[:24]


def probe_invidious_instance(item: tuple[str, str]) -> dict[str, Any]:
    base_url, region = item
    t0 = time.monotonic()
    verified = False
    api_reachable = False

    status, body = http_request(
        f"{base_url}/api/v1/videos/{PROBE_VIDEO_IDS[1]}?fields=adaptiveFormats",
        timeout=7.0,
    )
    if status == 200 and body:
        api_reachable = True
        try:
            parsed = json.loads(body.decode("utf-8", errors="ignore"))
            formats = parsed.get("adaptiveFormats") or []
            audio_urls = [
                f.get("url")
                for f in formats
                if isinstance(f, dict)
                and f.get("url")
                and str(f.get("type", "")).startswith("audio/")
            ]
            for a_url in audio_urls[:3]:
                if probe_audio_range(a_url):
                    verified = True
                    break
        except Exception:
            pass

    latency_ms = int((time.monotonic() - t0) * 1000)
    return {
        "url": base_url,
        "region": region,
        "verified": verified,
        "api_reachable": api_reachable,
        "latency_ms": latency_ms if (verified or api_reachable) else 9999,
    }


def main() -> None:
    repo_root = Path(__file__).resolve().parent.parent
    print("[PEGO] Probing InnerTube clients, Piped instances, and Invidious instances...")

    piped_candidates = fetch_piped_candidates()
    invidious_candidates = fetch_invidious_candidates()

    with concurrent.futures.ThreadPoolExecutor(max_workers=12) as pool:
        it_futures = [pool.submit(probe_innertube_client, c) for c in INNERTUBE_CLIENTS]
        piped_futures = [pool.submit(probe_piped_instance, c) for c in piped_candidates]
        inv_futures = [pool.submit(probe_invidious_instance, c) for c in invidious_candidates]

        innertube_results = [f.result() for f in it_futures]
        piped_results = [f.result() for f in piped_futures]
        inv_results = [f.result() for f in inv_futures]

    # Sort verified first, then fastest latency
    innertube_results.sort(key=lambda x: (not x["verified"], x["latency_ms"]))
    piped_results.sort(
        key=lambda x: (not x["verified"], not x["api_reachable"], x["latency_ms"])
    )
    inv_results.sort(
        key=lambda x: (not x["verified"], not x["api_reachable"], x["latency_ms"])
    )

    # Keep all verified/reachable instances, plus top seed fallbacks so residential phones always have candidates
    piped_selected = [
        {
            "url": p["url"],
            "region": p["region"],
            "verified": p["verified"],
            "latency_ms": p["latency_ms"],
        }
        for p in piped_results
        if p["verified"] or p["api_reachable"]
    ][:10]
    if len(piped_selected) < 4:
        existing = {p["url"] for p in piped_selected}
        for url, region in FALLBACK_PIPED_SEED:
            if url not in existing:
                piped_selected.append(
                    {"url": url, "region": region, "verified": False, "latency_ms": 9999}
                )
            if len(piped_selected) >= 6:
                break

    inv_selected = [
        {
            "url": i["url"],
            "region": i["region"],
            "verified": i["verified"],
            "latency_ms": i["latency_ms"],
        }
        for i in inv_results
        if i["verified"] or i["api_reachable"]
    ][:10]
    if len(inv_selected) < 4:
        existing = {i["url"] for i in inv_selected}
        for url, region in FALLBACK_INVIDIOUS_SEED:
            if url not in existing:
                inv_selected.append(
                    {"url": url, "region": region, "verified": False, "latency_ms": 9999}
                )
            if len(inv_selected) >= 6:
                break

    now_iso = dt.datetime.now(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    output = {
        "schema_version": 1,
        "updated_at": now_iso,
        "probe_video_id": PROBE_VIDEO_IDS[1],
        "soundcloud_fallback_enabled": True,
        "innertube_clients": innertube_results,
        "piped_instances": piped_selected,
        "invidious_instances": inv_selected,
    }

    targets = [
        repo_root / "config" / "audio_sources.json",
        repo_root / "app" / "src" / "main" / "assets" / "audio_sources.json",
    ]
    serialized = json.dumps(output, indent=2, ensure_ascii=False) + "\n"
    for target in targets:
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(serialized, encoding="utf-8")

    it_ok = sum(1 for x in innertube_results if x["verified"])
    piped_ok = sum(1 for x in piped_selected if x["verified"])
    inv_ok = sum(1 for x in inv_selected if x["verified"])
    print(
        f"[PEGO] Updated audio_sources.json ({now_iso}): "
        f"InnerTube verified={it_ok}/{len(innertube_results)}, "
        f"Piped verified={piped_ok}/{len(piped_selected)}, "
        f"Invidious verified={inv_ok}/{len(inv_selected)}"
    )


if __name__ == "__main__":
    main()
