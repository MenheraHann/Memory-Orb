"""Check packaged starter data against the working copy for one or more APKs."""
from collections import Counter
import hashlib
from pathlib import Path
import sys
from zipfile import ZipFile, ZIP_STORED


root = Path(__file__).resolve().parents[2] / "app/src/main/assets/starter"
prefix = "assets/starter/"
formats = {".mp4": 5, ".heic": 8}
backgrounds = {"assets/star-lake-ibl.jpg", "assets/star-lake.jpg", "assets/walnut.jpg"}
guide = {f"assets/guide/{page:02d}.webp" for page in range(1,6)}


scenery = {f"assets/worlds/{world}{suffix}.jpg" for world in ("lake","spring","reef","sand") for suffix in ("","-ibl")}



def require(ok, error):
    if not ok:
        raise SystemExit(error)


def check(apk, expected):
    require(apk.stat().st_size <= 300_000_000, f"Exceeds 300 MB download budget: {apk}")
    with ZipFile(apk) as archive:
        require(not any(n.startswith(("assets/tts/", "assets/voice/")) or
                        "libsherpa" in n or "libonnxruntime" in n for n in archive.namelist()),
                f"Unexpected voice components in {apk}")
        # Older four-scene builds must contain the entire set if present.
        extra = scenery if scenery.intersection(archive.namelist()) else set()
        require(Counter(n for n in archive.namelist() if n.startswith("assets/guide/")) == Counter(guide),
                f"Expected five guide pages in {apk}")
        for name in backgrounds | extra | guide:
            require(archive.read(name) == (root.parent.parent / name).read_bytes(), f"Different scenery: {name}")
        entries = [n for n in archive.namelist() if n.startswith(prefix)]
        require(Counter(entries) == Counter(expected.keys()), f"Unexpected starter inventory in {apk}")
        for n in archive.namelist():
            path = Path(n)
            if not n.startswith("assets/"):
                continue
            require(not n.startswith("assets/showcase/") and
                    not path.name.lower().startswith(("img_", "local_")), f"Private fixture in {apk}: {n}")
            if path.suffix.lower() in {*formats, ".mov", ".png", ".gif", ".jpg", ".heif", ".jpeg", ".mkv", ".m4v", ".webp"}:
                require(n in expected or n in backgrounds or n in extra or n in guide, f"Unexpected media in {apk}: {n}")
        for n, file in expected.items():
            if file.suffix in {*formats, ".jpg"}:
                require(archive.getinfo(n).compress_type == ZIP_STORED, f"Compressed media: {n}")
            require(archive.read(n) == file.read_bytes(), f"Different content: {n}")
    digest = hashlib.sha256()
    with apk.open("rb") as stream:
        for block in iter(lambda: stream.read(1048576), b""):
            digest.update(block)
    print(f"{digest.hexdigest()}  {apk}  ({apk.stat().st_size} bytes, {len(expected)} exact matches)")


if __name__ == "__main__":
    require(len(sys.argv) > 1, "Usage: python3 tools/starter/check-apk.py APK [APK ...]")
    rows = [line.split("\t") for line in (root / "index.tsv").read_text().splitlines()]
    credits = (root / "credits.txt").read_text()
    for name, title, _, _, _, size, codec in rows:
        require(codec == {".mp4": "MV-HEVC", ".heic": "HEIC"}.get(Path(name).suffix), f"Wrong codec: {name}")
        require(title and title in credits, f"Missing attribution: {name}")
        require(int(size) == (root / name).stat().st_size, f"Wrong manifest size: {name}")
    media = [row[0] for row in rows]
    require(Counter(Path(p).suffix for p in media) == formats, "Wrong starter format counts")
    names = media + [f"covers/{Path(p).stem}.jpg" for p in media] + ["credits.txt", "index.tsv"]
    expected = {prefix + n: root / n for n in names}
    require(len(expected) == 28 and all(p.stat().st_size for p in expected.values()), "Invalid starter files")
    for path in sys.argv[1:]:
        check(Path(path), expected)
