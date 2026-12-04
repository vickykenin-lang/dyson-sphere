#!/usr/bin/env python3
"""
Instagram Reels feed scraper.

Opens a real browser with YOUR logged-in Instagram, goes to the Reels feed,
"watches" each reel for a few seconds, then records data about every reel
Instagram actually showed you, in the order it showed them.

The password never passes through this script: you log in yourself in the
browser window the first time, and the session is kept in --profile-dir.

Data comes from the JSON Instagram's own web app loads (not from the page's
HTML), so it keeps working when the layout changes.
"""
import argparse
import csv
import json
import random
import re
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

# Login session and scraped data live OUTSIDE the repository: the repository is public, and the artifact
# builder ships every file in the working tree. A browser profile holds session cookies.
DATA_DIR = Path.home() / "instagram_reels"

FIELDS = [
    "seen_order", "seen_at", "shortcode", "url",
    "username", "full_name", "is_verified",
    "caption", "hashtags", "mentions",
    "likes", "comments", "views", "plays",
    "duration_sec", "audio", "audio_is_original",
    "posted_at", "data_found",
]

REEL_URL_RE = re.compile(r"instagram\.com/reels?/([A-Za-z0-9_-]+)")
HASHTAG_RE = re.compile(r"#(\w+)", re.UNICODE)
MENTION_RE = re.compile(r"@([A-Za-z0-9_.]+)")


# ---------------------------------------------------------------- parsing

def iter_dicts(obj):
    """Every dict nested anywhere inside obj."""
    stack = [obj]
    while stack:
        o = stack.pop()
        if isinstance(o, dict):
            yield o
            stack.extend(o.values())
        elif isinstance(o, list):
            stack.extend(o)


def looks_like_media(d):
    if not isinstance(d.get("code"), str):
        return False
    if not isinstance(d.get("user") or d.get("owner"), dict):
        return False
    if "taken_at" not in d:
        return False
    # keep videos/reels only (media_type 2 = video)
    if d.get("product_type") not in (None, "clips") and d.get("media_type") != 2:
        return False
    return True


def audio_of(m):
    cm = m.get("clips_metadata") or {}
    music = ((cm.get("music_info") or {}).get("music_asset_info")) or {}
    if music.get("title"):
        artist = music.get("display_artist") or ""
        return (f"{music['title']} - {artist}" if artist else music["title"]), False
    original = cm.get("original_sound_info") or {}
    if original:
        return original.get("original_audio_title") or "Original audio", True
    return "", ""


def parse_media(m):
    user = m.get("user") or m.get("owner") or {}
    cap = m.get("caption")
    text = (cap.get("text") or "") if isinstance(cap, dict) else (cap or "")
    audio, is_original = audio_of(m)
    taken = m.get("taken_at")
    posted = (datetime.fromtimestamp(taken, tz=timezone.utc).isoformat()
              if isinstance(taken, (int, float)) else "")
    duration = m.get("video_duration")
    return {
        "shortcode": m["code"],
        "url": f"https://www.instagram.com/reel/{m['code']}/",
        "username": user.get("username", ""),
        "full_name": user.get("full_name", ""),
        "is_verified": user.get("is_verified", ""),
        "caption": text,
        "hashtags": " ".join("#" + h for h in HASHTAG_RE.findall(text)),
        "mentions": " ".join("@" + u for u in MENTION_RE.findall(text)),
        "likes": m.get("like_count", ""),
        "comments": m.get("comment_count", ""),
        "views": m.get("view_count", "") if m.get("view_count") is not None else "",
        "plays": (m.get("play_count") if m.get("play_count") is not None
                  else m.get("ig_play_count", "")) or "",
        "duration_sec": round(duration, 1) if isinstance(duration, (int, float)) else "",
        "audio": audio,
        "audio_is_original": is_original,
        "posted_at": posted,
    }


def harvest(payload, cache):
    """Parse every reel found in a JSON payload into cache[shortcode]."""
    found = 0
    for d in iter_dicts(payload):
        if looks_like_media(d):
            rec = parse_media(d)
            old = cache.get(rec["shortcode"], {})
            # keep the richest version seen (some payloads omit counts)
            merged = {**rec, **{k: v for k, v in old.items() if v not in ("", None) and rec.get(k) in ("", None)}}
            cache[rec["shortcode"]] = merged
            found += 1
    return found


def load_json_text(text):
    text = text.strip()
    if text.startswith("for (;;);"):
        text = text[len("for (;;);"):]
    try:
        return json.loads(text)
    except ValueError:
        return None


# ---------------------------------------------------------------- output

def existing_shortcodes(csv_path):
    if not csv_path.exists():
        return set(), 0
    with csv_path.open(newline="", encoding="utf-8-sig") as f:
        rows = list(csv.DictReader(f))
    return {r["shortcode"] for r in rows if r.get("shortcode")}, len(rows)


def write_row(csv_path, row):
    new = not csv_path.exists()
    with csv_path.open("a", newline="", encoding="utf-8-sig" if new else "utf-8") as f:
        w = csv.DictWriter(f, fieldnames=FIELDS, extrasaction="ignore")
        if new:
            w.writeheader()
        w.writerow(row)


# ---------------------------------------------------------------- browser

def current_code(page):
    m = REEL_URL_RE.search(page.url)
    return m.group(1) if m else None


def harvest_page_scripts(page, cache):
    try:
        blobs = page.eval_on_selector_all(
            'script[type="application/json"]', "els => els.map(e => e.textContent)")
    except Exception:
        return
    for b in blobs:
        data = load_json_text(b or "")
        if data is not None:
            harvest(data, cache)


def ensure_logged_in(page):
    page.goto("https://www.instagram.com/", wait_until="domcontentloaded")
    page.wait_for_timeout(4000)
    if "/accounts/login" in page.url or page.locator('input[name="username"]').count():
        print("\n>> Browser window mein apne Instagram account se KHUD login karo.")
        print(">> Login ho jaye aur home feed dikhne lage, tab yahan Enter dabao.")
        input()


def go_next(page, prev_code):
    page.keyboard.press("ArrowDown")
    for _ in range(10):
        page.wait_for_timeout(500)
        if current_code(page) not in (None, prev_code):
            return True
    page.mouse.wheel(0, 900)  # fallback if the key did nothing
    for _ in range(10):
        page.wait_for_timeout(500)
        if current_code(page) not in (None, prev_code):
            return True
    return False


def run(args):
    from playwright.sync_api import sync_playwright

    out = Path(args.out).expanduser()
    out.parent.mkdir(parents=True, exist_ok=True)
    Path(args.profile_dir).expanduser().mkdir(parents=True, exist_ok=True)
    jsonl = out.with_suffix(".jsonl")
    already, order = existing_shortcodes(out)
    cache, pending = {}, []

    with sync_playwright() as p:
        ctx = p.chromium.launch_persistent_context(
            str(Path(args.profile_dir).expanduser()), headless=args.headless,
            viewport={"width": 1280, "height": 900}, locale="en-US")
        page = ctx.pages[0] if ctx.pages else ctx.new_page()

        def on_response(resp):
            u = resp.url
            if "instagram.com" in u and ("/graphql" in u or "/api/v1/" in u):
                pending.append(resp)
        page.on("response", on_response)

        def drain():
            while pending:
                resp = pending.pop(0)
                try:
                    data = load_json_text(resp.text())
                except Exception:
                    continue
                if data is not None:
                    harvest(data, cache)

        ensure_logged_in(page)
        page.goto("https://www.instagram.com/reels/", wait_until="domcontentloaded")
        page.wait_for_timeout(5000)
        harvest_page_scripts(page, cache)

        saved = 0
        prev = None
        misses = 0
        while saved < args.count:
            code = current_code(page)
            if code is None:
                print("Reels feed nahi khula. Instagram ne login ya checkpoint maanga ho sakta hai; browser dekho.")
                break

            watch = random.uniform(args.min_watch, args.max_watch)
            page.wait_for_timeout(int(watch * 1000))
            drain()
            if code not in cache:
                harvest_page_scripts(page, cache)

            if code in already:
                print(f"  skip {code} (pehle se file mein)")
            else:
                order += 1
                rec = cache.get(code, {"shortcode": code,
                                       "url": f"https://www.instagram.com/reel/{code}/"})
                row = {**rec,
                       "seen_order": order,
                       "seen_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
                       "data_found": code in cache}
                write_row(out, row)
                with jsonl.open("a", encoding="utf-8") as f:
                    f.write(json.dumps(row, ensure_ascii=False) + "\n")
                already.add(code)
                saved += 1
                print(f"[{saved}/{args.count}] @{row.get('username', '?')}  "
                      f"likes={row.get('likes', '')}  plays={row.get('plays', '')}  {row['url']}")

            prev = code
            if saved >= args.count:
                break
            if not go_next(page, prev):
                misses += 1
                if misses >= 3:
                    print("Agla reel load nahi hua, ruk raha hoon.")
                    break
            else:
                misses = 0

        ctx.close()
    print(f"\nDone. {saved} naye reels -> {out}  (raw: {jsonl})")


def main():
    ap = argparse.ArgumentParser(description="Instagram Reels feed se data nikaalo.")
    ap.add_argument("--count", type=int, default=30, help="kitne reels (default 30)")
    ap.add_argument("--min-watch", type=float, default=5, help="har reel kam se kam itne second dekho")
    ap.add_argument("--max-watch", type=float, default=12, help="har reel zyada se zyada itne second")
    ap.add_argument("--out", default=str(DATA_DIR / "reels_data.csv"),
                    help="CSV file (default ~/instagram_reels/reels_data.csv)")
    ap.add_argument("--profile-dir", default=str(DATA_DIR / "ig_profile"),
                    help="browser login yahan save hota hai (default ~/instagram_reels/ig_profile)")
    ap.add_argument("--headless", action="store_true", help="browser window mat dikhao (pehle login ho chuka ho tab)")
    args = ap.parse_args()
    if args.min_watch > args.max_watch:
        sys.exit("--min-watch, --max-watch se bada nahi ho sakta")
    run(args)


if __name__ == "__main__":
    main()
