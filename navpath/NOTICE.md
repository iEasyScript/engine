# navpath

The route planner the web walker plans on. The launcher runs one copy per machine on localhost.

The source is ShaggyHW's navpathService (https://github.com/ShaggyHW/navpathService), vendored at
commit 72536ef3dee34a6167454f797463f9c71ebc5230 (2026-12-08). The upstream repository has no licence;
we build it, ship it to players and keep its source here, in this public repository, with its author's permission.

Our changes on top of upstream:
- `rust/navpath-core/src/snapshot/reader.rs`: the memory-map advice and locking calls are Unix-only
  in memmap2, so they are compiled on Unix only. On Windows the snapshot reads without them.
- `.cargo/config.toml` targets x86-64-v3 instead of the build host's CPU.
- No `rust-toolchain.toml`: it builds on stable Rust.
- `/route` and `/route_area` name every macro, global teleport and fairy ring action with a `macro`
  block (`{"kind", "id"}`), and take `exclude_macros` (a list of those) to route around them. Excluding
  requests skip the route and sub-path caches and build their own profile artifacts. Origin-gated
  teleports carry the same `macro` block, and their anchored hops are kept when a request excludes macros.

`worldReachableTiles.db` is upstream's map at the commit in `UPSTREAM`, kept unchanged here. To take a newer upstream
map, replace the file and the commit together.

`added/` holds areas upstream's map lacks entirely, one CSV per area in the map's `tiles` columns, generated from the
game cache with `./gradlew :client-plugin-engine:navpathTiles -Pseed=x,y,plane -Pout=<path>/<area>.csv` (the
engine's own collision, whose move bits are the map's direction bits); `-Pnear=list.txt` takes a list of `x y plane`
lines instead and starts from the walkable tile nearest each, and `navpathLocs -Pbox=minX,minY,maxX,maxY` lists the
clickable locs in a box, the candidates for an area's ways in (`-Ploc=ID` finds a loc's placements instead, shells
that transform into it included), and `npcSpawns -Pnpc=ID,...` lists where the cache spawns npcs. The paths are relative
to `client-plugin-engine/`. CI
adds the files to its copy of the map before shipping it; a tile upstream already has keeps upstream's row, and a
diagonal step the cache allows only one way is evened out, since navpath's builder needs every step mirrored.
`NavpathTilesTest` checks the generator against an area upstream maps and each added area against the cache. Once
upstream maps an area, delete its file.
- `tzekhaar-front.csv`: the TzekHaar Front, from the War's Retreat portal's landing to TzKal-Zuk.
- `warforge.csv`, `stormguard-citadel.csv`, `infernal-source-depths.csv`, `everlight-underwater-cave.csv`,
  `orthen-nodon-west.csv`, `moonrise-temple-depths.csv`: the Archaeology dig-site areas whose excavation hotspots
  upstream has no tiles around. Each is reached only through obstacles upstream's map does not have yet, so they
  route once upstream adds those.

`dangerAreas.txt` is upstream's danger areas. The service builds it in and uses it when no file sits beside the
graph, which is how the launcher runs it.
