"""Collect candidate animal photos from Wikimedia Commons for MDIP evaluation.

Unlike Google Images HTML scraping, this uses a documented public MediaWiki API.
Every photograph MUST be visually checked before its folder is treated as truth.
The manifest preserves original file-page URLs, authors and licenses.

From your projectmultimedia directory:
    python -m pip install requests Pillow
    python download_commons_holdout.py --target 12
    python evaluate_holdout.py --data data/qa_holdout --model auto --threshold .60

No local YOLO inference or SQLite changes happen here.
"""
from __future__ import annotations
import sys as _sys
from pathlib import Path as _P
_sys.path.insert(0, str(_P(__file__).resolve().parents[1]))
from mdip_paths import find_repo  # noqa: E402

import argparse
import csv
import hashlib
import io
import re
import time
from pathlib import Path
from urllib.parse import quote

import requests
from PIL import Image, ImageOps, UnidentifiedImageError
from requests.adapters import HTTPAdapter
from urllib3.util.retry import Retry

CLASSES = ("bird", "cat", "dog", "horse", "cow", "zebra")
API = "https://commons.wikimedia.org/w/api.php"
VALID_MIMES = {"image/jpeg", "image/png", "image/webp", "image/tiff"}
MANIFEST_FIELDS = ("class", "file", "commons_title", "file_page", "author", "license", "license_url", "image_url", "sha256")
BAD_TITLE_PARTS = ("drawing", "painting", "logo", "symbol", "cartoon", "illustration", "sculpture", "taxiderm", "diagram", "coat of arms", "map", "stamp", "toy", "plush", "carpet", "statue", "sketch", "figurine")
OTHER_CLASSES = {"bird": ("cow", "horse", "zebra", "dog", "cat"), "cat": ("dog", "horse", "zebra", "cow"), "dog": ("cat", "horse", "cow", "zebra"), "horse": ("zebra", "dog", "cat", "cow"), "cow": ("horse", "dog", "cat", "zebra"), "zebra": ("cat", "dog", "horse", "cow")}
SYNONYMS = {"bird": ("bird", "sparrow", "parrot", "eagle", "owl", "robin", "kingfisher", "pigeon"),
            "cat": ("cat", "kitten", "feline"), "dog": ("dog", "puppy", "canine"),
            "horse": ("horse", "pony", "stallion", "mare"), "cow": ("cow", "cattle", "calf", "bovine"),
            "zebra": ("zebra", "equus quagga")}


def text_only(html: str) -> str:
    import html as htmlmod
    return htmlmod.unescape(re.sub(r"<[^>]+>", " ", html)).strip()


def dhash(im: Image.Image) -> int:
    gray = ImageOps.grayscale(im).resize((9, 8), Image.Resampling.LANCZOS)
    pix = list(gray.get_flattened_data() if hasattr(gray, "get_flattened_data") else gray.getdata())
    result = 0
    for y in range(8):
        for x in range(8):
            result = (result << 1) | int(pix[9 * y + x] > pix[9 * y + x + 1])
    return result


def load_existing(folder: Path):
    seen = []
    if not folder.exists():
        return seen
    for file in folder.rglob("*"):
        if not file.is_file() or file.suffix.lower() not in {".jpg", ".jpeg", ".png", ".webp"}:
            continue
        try:
            with Image.open(file) as im:
                seen.append(dhash(im))
        except (OSError, ValueError, UnidentifiedImageError):
            pass
    return seen


def session_for(contact: str) -> requests.Session:
    s = requests.Session()
    # Wikimedia requests a meaningful User-Agent. A public URL/email is optional
    # but recommended, e.g. --contact https://github.com/your-public-profile.
    useragent = f"MDIPStudentEvaluation/1.0 ({contact or 'academic course project'}) python-requests/{requests.__version__}"
    s.headers.update({"User-Agent": useragent, "Accept": "application/json,image/*;q=0.9,*/*;q=0.5"})
    retry = Retry(total=3, connect=3, read=2, backoff_factor=1.2,
                  status_forcelist=[429, 500, 502, 503, 504],
                  allowed_methods=frozenset(["GET"]), respect_retry_after_header=True)
    s.mount("https://", HTTPAdapter(max_retries=retry))
    return s


def search_files(session: requests.Session, label: str, continuation: dict | None = None):
    params = {"action": "query", "format": "json", "formatversion": 2,
              "generator": "search", "gsrsearch": f'"{label}" filetype:bitmap',
              "gsrnamespace": 6, "gsrlimit": 40,
              "prop": "imageinfo", "iiprop": "url|mime|extmetadata", "iiurlwidth": 800,
              "iiextmetadatafilter": "LicenseShortName|LicenseUrl|Artist"}
    if continuation:
        params.update(continuation)
    r = session.get(API, params=params, timeout=(8, 25))
    r.raise_for_status()
    data = r.json()
    if "error" in data:
        raise RuntimeError(str(data["error"]))
    return (data.get("query", {}).get("pages", []) or []), data.get("continue")


def appears_relevant(title: str, label: str) -> bool:
    t = title.removeprefix("File:").replace("_", " ").lower()
    if any(x in t for x in BAD_TITLE_PARTS):
        return False
    if any(re.search(r"\b" + re.escape(x) + r"\b", t) for x in OTHER_CLASSES[label]):
        return False
    if label == "zebra" and any(x in t for x in ("zebrafish", "zebra fish", "zebra finch", "zebra crossing")):
        return False
    if label == "cow" and "cowbird" in t:
        return False
    if label == "cat" and "catfish" in t:
        return False
    return any(re.search(r"\b" + re.escape(x) + r"\b", t) for x in SYNONYMS[label])


def download_image(session: requests.Session, url: str) -> Image.Image:
    with session.get(url, stream=True, timeout=(8, 35)) as response:
        response.raise_for_status()
        data = bytearray()
        for part in response.iter_content(64 * 1024):
            if not part:
                continue
            data.extend(part)
            if len(data) > 9 * 1024 * 1024:
                raise ValueError("Image download exceeds 9 MB")
    with Image.open(io.BytesIO(data)) as im:
        im.load()
        im = ImageOps.exif_transpose(im).convert("RGB")
        if min(im.size) < 240:
            raise ValueError(f"Photo too small: {im.size}")
        if max(im.size) / min(im.size) > 4:
            raise ValueError(f"Extreme aspect ratio: {im.size}")
        im.thumbnail((1600, 1600), Image.Resampling.LANCZOS)
        return im.copy()


def saved_rows(file: Path):
    if not file.exists():
        return []
    with file.open("r", newline="", encoding="utf-8-sig") as f:
        return list(csv.DictReader(f))


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--target", type=int, default=12, help="Target candidate images per animal class")
    ap.add_argument("--max-pages", type=int, default=6, help="Max Commons search pages per class")
    ap.add_argument("--root", type=Path, default=find_repo(), help="MDIP repository root")
    ap.add_argument("--contact", default="", help="Optional public URL or email identifying your academic API client")
    ap.add_argument("--delay", type=float, default=0.7, help="Seconds between image requests")
    args = ap.parse_args()
    if not 1 <= args.target <= 50 or not 1 <= args.max_pages <= 20 or args.delay < 0:
        ap.error("Use 1..50 target, 1..20 max-pages, and nonnegative delay")
    root = args.root.resolve()
    dest = root / "java_code" / "database" / "qa_holdout"
    dest.mkdir(parents=True, exist_ok=True)
    manifest = root / "java_code" / "database" / "qa_holdout_sources.csv"
    rows = saved_rows(manifest)
    seen = load_existing(dest) + load_existing(root / "java_code" / "database" / "image_store")
    session = session_for(args.contact)

    for label in CLASSES:
        folder = dest / label
        folder.mkdir(parents=True, exist_ok=True)
        current = len([p for p in folder.iterdir() if p.suffix.lower() in {".jpg", ".jpeg", ".png", ".webp"}])
        if current >= args.target:
            print(f"[{label}] already has {current} photos")
            continue
        print(f"\n[{label}] collecting {args.target-current} Commons candidate photos...")
        cont = None
        for page_num in range(args.max_pages):
            if current >= args.target:
                break
            try:
                pages, cont = search_files(session, label, cont)
            except (requests.RequestException, RuntimeError, ValueError) as e:
                print(f"[{label}] Commons API error: {type(e).__name__}: {e}")
                print("TIP: check internet access, and supply --contact with your public profile URL if required.")
                break
            if not pages:
                break
            for page in pages:
                if current >= args.target:
                    break
                title = page.get("title", "")
                if not appears_relevant(title, label):
                    continue
                infos = page.get("imageinfo") or []
                if not infos:
                    continue
                info = infos[0]
                if info.get("mime") not in VALID_MIMES:
                    continue
                photo_url = info.get("thumburl") or info.get("url")
                if not photo_url:
                    continue
                try:
                    photo = download_image(session, photo_url)
                    h = dhash(photo)
                    if any((h ^ old).bit_count() <= 3 for old in seen):
                        continue
                    number = 1
                    while (folder / f"{label}_{number:03d}.jpg").exists():
                        number += 1
                    outfile = folder / f"{label}_{number:03d}.jpg"
                    photo.save(outfile, format="JPEG", quality=92, optimize=True)
                    checksum = hashlib.sha256(outfile.read_bytes()).hexdigest()
                    meta = info.get("extmetadata", {})
                    getmeta = lambda field: text_only(meta.get(field, {}).get("value", ""))
                    rows.append({"class": label, "file": outfile.relative_to(root).as_posix(),
                        "commons_title": title,
                        "file_page": info.get("descriptionurl") or "https://commons.wikimedia.org/wiki/" + quote(title.replace(" ", "_")),
                        "author": getmeta("Artist"), "license": getmeta("LicenseShortName"),
                        "license_url": getmeta("LicenseUrl"), "image_url": info.get("url", photo_url),
                        "sha256": checksum})
                    seen.append(h)
                    current += 1
                    print(f"[{label}] {current}/{args.target}: {outfile.name}  (review label before using)")
                except (requests.RequestException, OSError, ValueError, UnidentifiedImageError) as e:
                    print(f"[{label}] skipped {title[:45]}: {type(e).__name__}")
                time.sleep(args.delay)
            if not cont:
                break
            time.sleep(max(args.delay, 0.5))
        print(f"[{label}] saved {current}/{args.target} candidates")

    with manifest.open("w", newline="", encoding="utf-8-sig") as f:
        w = csv.DictWriter(f, fieldnames=MANIFEST_FIELDS)
        w.writeheader()
        w.writerows(rows)
    print("\nCandidate images folder:", dest)
    print("Sources/licensing manifest:", manifest)
    print("REQUIRED: Visually inspect all photos; remove wrong-class/multi-animal/duplicate ones.")
    print("REQUIRED: Review source file-page licenses and required attribution in the manifest.")
    print("Only then run: python evaluate_holdout.py --data data/qa_holdout --model auto --threshold 0.60")


if __name__ == "__main__":
    main()
