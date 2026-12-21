# Vanilla+ data packs and Polymer mods: crossplay evaluation notes

> [!IMPORTANT]
> **This branch does not install, bundle, download or pin anything listed here.** `dependencies.lock.json`, `fabric/mods/` and `fabric/world/datapacks/` are unchanged. This page is research for an operator who wants to try these projects on a **copy** of the server.

Research date: 2026-12-20. Versions and dependencies were read from the Modrinth API (`api.modrinth.com/v2/project/<slug>`), from the released files themselves (`pack.mcmeta`, `fabric.mod.json`), and from the Mojang version manifest. Anything not checked that way is marked **unverified**. Nothing here was loaded on this server, and nothing was tested with a Java or Bedrock client.

## This server's baseline

| Component | Pinned here |
|---|---|
| Minecraft | `26.4-snapshot-5` (released 2026-10-20). This is a snapshot from before 26.4. |
| Data pack format | **125.0**. Resource pack format: 100.2. World version: 5125. All read from the official server jar's `version.json`. |
| For comparison, 26.4 release | Data pack format **129.0**. Resource pack format: 104.0. World version: 5136. |
| Fabric | Loader 0.20.1, Fabric API 0.164.1+26.4 |
| Polymer | `polymer-bundled-0.18.5-infinity-snapshot5`, a local patch. Upstream Polymer 0.18.x targets 26.3; 0.19.x targets 26.4 / 26.4-rc-1. |
| Crossplay | Geyser-Standalone 2.11.3, Floodgate (patched), ViaFabric/ViaBackwards (patched) |

## Snapshot 5 caveats (these apply to every item)

1. **Nothing below has a release for `26.4-snapshot-5`.** Modrinth lists no `26.4-snapshot-*` builds for any of these projects. Releases target 26.3, 26.4 or 26.4.1, or something older.
2. **The `pack_format` doesn't match.** Snapshot 5 uses data format 125. In the packs checked, the declared ranges were: Terralith `121–121`, Dungeons and Taverns `121–121`, Nullscape `129–129`, Amplified Nether `129–129`. None includes 125. The one Vanilla Tweaks pack sampled (Multiplayer Sleep, MC 26.4) declares `121–129`, which does. A pack outside its range is flagged as incompatible. Whether a dedicated server still loads it is **unverified**. Even if it loads, worldgen JSON written for another format can fail to parse, and a failure in a worldgen registry can stop the server from starting.
3. **Worldgen packs only affect chunks that have not been generated yet.** Chunks that already exist stay as they are, and you get hard seams at the border. Nullscape replaces the End's `dimension_type` (height 384). Changing an existing dimension's height under saved chunks is risky. Use a **fresh world**, or a fresh copy of the world, and follow the backup discipline in [WORLD_REFRESH.md](WORLD_REFRESH.md). The launcher never regenerates terrain for you.
4. **Polymer mods must match the patched Polymer 0.18.5 snapshot5 jar.** Current upstream builds either require a newer Polymer or bundle newer Polymer modules (details below). Fabric Loader generally selects the highest version of a duplicated nested mod. A bundled `polymer-core 0.19.x` could therefore displace the patched 0.18.5 core, or mix modules from 0.18.5 and 0.19.x. Expect to rebuild each mod against the patched jar. That is source work, not a drop-in.
5. **Upgrading the world to 26.4 is one-way.** 26.4 has world version 5136, and snapshot 5 has 5125. Switching to the 26.4 release to get matching packs would upgrade the world, and there is no going back. That would also require new Infinity, Polymer, Geyser and Via builds.
6. **Launcher jar cleanup:** `server/server.py` (`lines 74–92`) only removes superseded jars whose filenames start with `MANAGED_MODS` (`Infinity-Armor-`, `fabric-api-`, `polymer-bundled-`, `Floodgate-Fabric-`, `floodgate-fabric-`, `ViaFabric-`, `ViaVersion-`, `ViaBackwards-`) when they are not pinned in `dependencies.lock.json`. Other unmanaged jars in `fabric/mods/` are left alone; still test on a copy.

## Bedrock / Geyser behaviour (general)

- **Worldgen data packs** place only vanilla blocks and use vanilla structure mechanics. Bedrock players receive normal block data, so they see the terrain and the structures.
- **Custom biomes** (Terralith, Nullscape) don't exist on Bedrock. Geyser has to show them as some vanilla biome, so Bedrock players will likely see default or plains-like grass, foliage, sky and fog tints. The exact fallback is **unverified**.
- **World height:** Bedrock's Nether is limited to 128 blocks, and its End to 256 (**unverified for this Geyser build**).
  - Amplified Nether generates terrain up to Y=256. Bedrock players probably can't see or reach anything above Y=128 unless Geyser's nether-roof workaround is enabled, and that option tints the fog.
  - Nullscape's End is 384 blocks tall. Anything above Bedrock's limit is likely invisible to Bedrock players.
- **Polymer content** reaches clients as vanilla stand-ins: vanilla base items, vanilla block states, virtual or display entities. Java clients get the real look through Polymer's server resource pack.
  - Bedrock clients get no Java resource pack. They see the vanilla stand-in, unless someone writes Geyser custom mappings and a `.mcpack`.
  - Bedrock has no native display entities. Models built from display entities, such as some mob or furniture visuals, may be invisible on Bedrock (**unverified per mod**).
  - Chest-style GUIs (sgui) are usually translated by Geyser (**unverified per mod**).

## Projects

### World generation data packs

| Project | Source / author | Type | What it adds | Latest verified MC (Modrinth, 2026-12-20) | Bedrock notes |
|---|---|---|---|---|---|
| **Terralith** | https://modrinth.com/datapack/terralith (Stardust Labs: Starmute, catter1, Apollo). Custom Stardust Labs License. | Data pack. The Fabric/NeoForge jar builds require **Lithostitched**. | Almost 100 overworld biomes made of vanilla blocks, plus small structures. Replaces the overworld `dimension` and noise settings. | **26.3** (`2.6.5+26.3`, published 2026-09-27; data pack declares format 121). **No 26.4 release.** | Terrain is visible. Biome tints/names are lost on Bedrock. |
| **Nullscape** | https://modrinth.com/datapack/nullscape (Stardust Labs). Custom Stardust Labs License. | Data pack. Also a loader jar with no dependencies. | Rebuilds End terrain and adds a few End biomes/structures. End `dimension_type` becomes 0–384. | **26.4, 26.4.1** (`2.0.1+26.4`, published 2026-12-17; format 129–129) | Terrain is visible up to Bedrock's End height limit. Custom biomes fall back to vanilla. |
| **Amplified Nether** | https://modrinth.com/datapack/amplified-nether (Stardust Labs). Custom Stardust Labs License. | Data pack. Also a loader jar. | Nether terrain is twice as tall (generated up to Y=256) and amplified. Overrides vanilla Nether noise settings and features. Reported to conflict with Incendium (**unverified**). | **26.4, 26.4.1** (`1.3.1+26.4`, published 2026-12-17; format 129–129) | See the height note above: Bedrock probably sees only Y<128 without Geyser's nether-roof workaround. |

### Structure packs

| Project | Source / author | Type | What it adds | Latest verified MC | Bedrock notes |
|---|---|---|---|---|---|
| **Dungeons and Taverns** | https://modrinth.com/datapack/dungeons-and-taverns (NovaWostra and team). All Rights Reserved; do not redistribute. | Data pack. `+mod` jar variants have no dependencies. | Vanilla-style dungeons, taverns and other structures (`nova_structures` namespace). Ships `assets/dnt/lang`, which vanilla clients don't receive. Whether the text has fallbacks is **unverified**. | Modrinth tags `6.2.0` for **26.3 and 26.4**, but its `pack.mcmeta` declares format **121–121** (26.3 only). | Only vanilla blocks, so Bedrock sees the structures. |
| **YUNG's Better Dungeons** | https://modrinth.com/mod/yungs-better-dungeons (YUNGNICKYOUNG). LGPL-3.0. | **Fabric mod, not a data pack.** Requires **YUNG's API**, **Cloth Config** and Fabric API. YUNG's API is **not** a Polymer mod. | Redesigned dungeons: catacombs, undead fortresses, small dungeons. | **26.1.1 / 26.1.2** (`26.1.2-Fabric-6.1.1`, published 2026-09-10). No 26.3 or 26.4 build. | Modrinth marks Better Dungeons client-side "unsupported" (server-only). YUNG's API is marked client "required". Whether vanilla Java or Bedrock clients can join with it installed is **unverified**. |

### Vanilla Tweaks

**Source:** https://vanillatweaks.net. Download through the site's pickers. These packs are not on Modrinth, and redistribution terms are **unverified**, so don't commit the zips.

| Part | Side | Status |
|---|---|---|
| **Data packs** | Server (world `datapacks/`) | The 26.4 catalogue exists: 57 packs in 6 categories, including Multiplayer Sleep, Homes/Back/Spawn, Anti Creeper Grief and Armor Statues. The one pack sampled (Multiplayer Sleep v2.6.19, MC 26.4) declares format **121–129**, which includes snapshot 5's 125. Other packs are **unverified**. |
| **Crafting tweaks** | Server (a single data pack) | The 26.4 catalogue has 27 tweaks (e.g. Back to Blocks, Double Slabs, Rotten Flesh to Leather). The format range is **unverified**. |
| **Resource packs** | **Client-side** | Not a server feature. Java players would install them themselves. Bedrock can't use them. Don't plan around them. |

Bedrock notes: these packs are mostly function, scoreboard and recipe based, so they should work for Bedrock players through the server. Packs that depend on chat clicks, books or player heads may behave differently on Bedrock (**unverified per pack**).

### Polymer server-side mods

| Project | Source / author | Type and dependencies | What it adds | Latest verified MC | Snapshot 5 blocker found |
|---|---|---|---|---|---|
| **Polymer Patch for Friends&Foes** | https://modrinth.com/mod/friends-and-foes-polymer (DrexHD; source https://github.com/DrexHD/friends-and-foes-patch). MIT. | Fabric/Quilt, server-only. Requires **Friends&Foes** (https://modrinth.com/mod/friends-and-foes, Faboslav, CC-BY-NC-ND-4.0) and Polymer. Bundles `factorytools 0.13.0+26.4`. | Lets Friends&Foes run without the mod on clients. F&F adds mob-vote mobs (Copper Golem, Crab, Glare, Moobloom, Iceologer, Rascal, Tuff Golem, Wildfire, Illusioner, Zombie Horse) and some worldgen. | Patch `5.0.7-0+26.4` targets **26.4 / 26.4.1**. F&F `5.0.9+mc26.4` targets **26.4**. | The patch requires `polymer-core >=0.18.7`, but this server has 0.18.5. F&F 26.4 requires `minecraft >=26.4`, which a 26.4 snapshot likely doesn't satisfy (inference from Fabric's version ordering). Bedrock rendering of the mobs is **unverified**. |
| **Construction Wand (Polymer Port)** | https://modrinth.com/mod/construction-wand-polymer (Jong). MIT. Base mod: https://modrinth.com/mod/construction-wand-fabric (Jong, unofficial Fabric port of theta-dev's Forge mod, which stops at 1.20.2). | Fabric enabler that requires Construction Wand (Fabric) `>=2.0.0`, `polymer-core`, `polymer-resource-pack` and `sgui`. Bundles `polymer-core 0.16.0+26.1.1`. | Wands that place many blocks at once, usable without a client mod. | Polymer Port `Universal-1.0.1`: 26.1–26.2. Base mod `2.1.3+26.3`: **26.3**. | The base mod declares `minecraft ~26.3`, so it won't load on 26.4-snapshot-5. Bedrock sees a vanilla stand-in item (**unverified**). |
| **Polydex** | https://modrinth.com/mod/polydex (Patbox; source https://github.com/Patbox/polydex). LGPL-3.0. | Fabric, server-only. Bundles sgui, placeholder-api and `polymer-resource-pack`, among others. | Shows a tooltip for the targeted block or entity, plus a recipe-viewer GUI, for vanilla clients. | `1.12.0+26.4-rc-1`: 26.4-rc-1, 26.4, 26.4.1. `1.11.0`: 26.3. | 1.12.0 bundles `polymer-resource-pack 0.19.0`, which would mismatch the patched 0.18.5. 1.11.0 bundles 0.18.0 and declares `minecraft >=26.1-` (accepts snapshots), so it is the most plausible candidate, but **untested**. Bedrock display of tooltips and GUI is **unverified**. |
| **Polymer – Quality of Life** | https://modrinth.com/mod/polymer-qol (DrexHD; source https://github.com/DrexHD/polymer-qol). MIT. | **Client + server mod.** Its README says it must be installed on both. It has `main` and `client` entrypoints. Bundles `polymer-core 0.19.0+26.4-rc-1`. | Client-side mining of Polymer blocks, fewer false block updates, and less arm swing on fake note blocks, but only for players who install it. | `1.0.3+26.4`: 26.4 / 26.4.1 | **Not suitable** for a vanilla-client, crossplay server: Bedrock and vanilla Java clients get nothing from it. Its bundled polymer-core 0.19 could also displace the patched 0.18.5. Not recommended. |

## Recommended evaluation procedure (on a copy only)

1. **Back up.** Use **Save & Stop**, then click **Back up stopped world** in the local host panel (`server/dashboard.html`) and confirm the stopped-world ZIP exists under `backups/` (**Save & Stop** alone does not create a backup; the launcher only creates an automatic backup before starting an existing world). `verify_backup.py` is a read-only checker for backup manifests. Copy the whole server folder to a separate test folder. Don't touch the live `fabric/world`.
2. **Use a fresh world on the copy.** Set a new `level-name` in the copy's `fabric/server.properties` (and `level-type` if needed). Put the data pack zips in `<new world>/datapacks/` **before** the first start, so they shape the world from its first chunk.
3. **Start the test server and check the console** for pack-format warnings and worldgen or registry parse errors. Then run `/version` (it reports data pack version 125) and `/datapack list`. Make sure each pack shows as enabled.
4. **Check the world.** Teleport to unexplored areas (`/locate biome`, `/locate structure`). Confirm new terrain and structures appear, and that old chunks are untouched if you used a world copy.
5. **For Polymer mods,** add one jar at a time. Confirm in the log that the patched `polymer-core 0.18.5-infinity-snapshot5` is still the version that loads.
6. **Client check.** Join with a vanilla Java client at snapshot 5 (and an older Java version through ViaBackwards, if you support that). Then join with a Bedrock client through Geyser/Floodgate. Check terrain, structures, biome colours, Nether/End height, items, mobs and GUIs on both.
7. **Before any live change,** write down every jar or zip with its SHA-256 and source URL. Pinning anything in `dependencies.lock.json` is a separate, explicitly approved change.

## Unverified items (summary)

- Whether a dedicated 26.4-snapshot-5 server loads packs whose format range excludes 125, and whether their worldgen JSON parses.
- The pack format of Vanilla Tweaks packs other than Multiplayer Sleep, and of the crafting-tweaks pack.
- The exact biome fallback Geyser uses for custom biomes, and height clipping in the Nether/End on Bedrock with Geyser 2.11.3.
- Whether a 26.4 snapshot satisfies `minecraft >=26.4` (Friends&Foes). This is inferred from Fabric's version ordering, not tested.
- Whether vanilla or Bedrock clients can join with YUNG's API installed. Bedrock rendering of Friends&Foes mobs, Construction Wand items and Polydex tooltips.
- Whether Dungeons and Taverns' language strings fall back cleanly without the client resource pack.
- Amplified Nether's incompatibility with Incendium. Vanilla Tweaks' redistribution terms.
- How extra unmanaged jars interact with future launcher/runtime upgrades beyond `server/server.py`'s `MANAGED_MODS` cleanup list.
