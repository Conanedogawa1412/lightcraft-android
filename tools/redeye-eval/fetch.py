#!/usr/bin/env python3
"""Download the red eye test portraits listed in portraits.csv into a folder (never into the repository).

The photos are from the Open Images dataset (validation set), each under the licence named in the manifest
(Creative Commons Attribution 2.0 for all of them), with its author and original page. Only the list is kept in
the repository; the photos are fetched at test time and checked against their SHA-256.

    python3 tools/redeye-eval/fetch.py <out folder> [--min 20]
"""

import csv
import hashlib
import os
import sys
import time
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))


def fetch(url: str, tries: int = 4) -> bytes:
    for k in range(tries):
        try:
            with urllib.request.urlopen(url, timeout=60) as r:
                return r.read()
        except Exception as e:  # network hiccups: retried with a back-off
            if k == tries - 1:
                raise
            print(f"  retry {url}: {e}", file=sys.stderr)
            time.sleep(2 ** k)
    raise RuntimeError("unreachable")


def main() -> int:
    out = sys.argv[1]
    need = int(sys.argv[sys.argv.index("--min") + 1]) if "--min" in sys.argv else 20
    os.makedirs(out, exist_ok=True)
    rows = list(csv.DictReader(open(os.path.join(HERE, "portraits.csv"), newline="")))
    ok = 0
    for r in rows:
        path = os.path.join(out, r["name"] + ".jpg")
        if os.path.exists(path) and hashlib.sha256(open(path, "rb").read()).hexdigest() == r["sha256"]:
            ok += 1
            continue
        try:
            data = fetch(r["url"])
        except Exception as e:
            print(f"{r['name']}: not downloaded ({e})", file=sys.stderr)
            continue
        if hashlib.sha256(data).hexdigest() != r["sha256"]:
            print(f"{r['name']}: checksum differs, left out", file=sys.stderr)
            continue
        open(path, "wb").write(data)
        ok += 1
    print(f"{ok} of {len(rows)} portraits ready in {out}")
    return 0 if ok >= need else 1


if __name__ == "__main__":
    sys.exit(main())
