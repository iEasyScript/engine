#!/usr/bin/env python3
"""Adds the areas in navpath/added/*.csv to a copy of upstream's map. A tile upstream already has keeps upstream's row.

The cache's collision can let a diagonal step go one way only, which navpath's builder refuses (its search needs every
walk edge mirrored). Each added tile's diagonals are evened out against the tile they lead to: between two added tiles
the step is kept only when both allow it, and against an upstream tile the added one follows upstream's row.
"""
import csv
import glob
import os
import sqlite3
import sys

L, B, R, T = 1, 2, 4, 8
DIAGONALS = {4: ((-1, 1), T | L, B | R, 6), 5: ((-1, -1), B | L, T | R, 7),
             6: ((1, -1), B | R, T | L, 4), 7: ((1, 1), T | R, B | L, 5)}


def has(mask, bits):
    return mask & bits == bits


def even_out_diagonals(db, added):
    tiles = {}
    for plane in {p for _, _, p in added}:
        xs = [x for x, _, p in added if p == plane]
        ys = [y for _, y, p in added if p == plane]
        rows = db.execute("SELECT x, y, walk_mask FROM tiles WHERE plane = ? AND x BETWEEN ? AND ? AND y BETWEEN ? AND ?",
                          (plane, min(xs) - 1, max(xs) + 1, min(ys) - 1, max(ys) + 1))
        tiles.update({(x, y, plane): mask for x, y, mask in rows})
    changed = {}
    for (x, y, plane) in sorted(added):
        for bit, ((dx, dy), mine, theirs, mirror) in DIAGONALS.items():
            other = (x + dx, y + dy, plane)
            here = tiles[(x, y, plane)]
            there = tiles.get(other)
            if there is None or not (has(here, mine) and has(there, theirs)):
                continue
            out, back = bool(here & (1 << bit)), bool(there & (1 << mirror))
            if out == back:
                continue
            if other in added:
                tiles[(x, y, plane)] = here & ~(1 << bit)
                tiles[other] = there & ~(1 << mirror)
                changed[other] = tiles[other]
            else:
                tiles[(x, y, plane)] = here | (1 << bit) if back else here & ~(1 << bit)
            changed[(x, y, plane)] = tiles[(x, y, plane)]
    db.executemany("UPDATE tiles SET walk_mask = ? WHERE x = ? AND y = ? AND plane = ?",
                   [(mask, x, y, plane) for (x, y, plane), mask in changed.items()])
    return len(changed)


def main():
    map_db, added_dir = sys.argv[1], sys.argv[2]
    files = sorted(glob.glob(os.path.join(added_dir, "*.csv")))
    db = sqlite3.connect(map_db)
    try:
        added = set()
        for path in files:
            with open(path, newline="") as f:
                rows = [(int(r["x"]), int(r["y"]), int(r["plane"]), int(r["walk_mask"]), int(r["RegionID"])) for r in csv.DictReader(f)]
            fresh = [r for r in rows if db.execute("SELECT 1 FROM tiles WHERE x = ? AND y = ? AND plane = ?", r[:3]).fetchone() is None]
            db.executemany("INSERT INTO tiles (x, y, plane, walk_mask, RegionID) VALUES (?, ?, ?, ?, ?)", fresh)
            added.update(r[:3] for r in fresh)
            print(f"{os.path.basename(path)}: {len(fresh)} of {len(rows)} tiles added")
        if added:
            print(f"diagonals evened out on {even_out_diagonals(db, added)} tiles")
        db.commit()
    finally:
        db.close()


if __name__ == "__main__":
    main()
