# Recommended Mods & Compatibility Guide

> [!IMPORTANT]
> **Target runtime:** InfinityCraft MC runs **Minecraft `26.4-snapshot-5`** (protocol `1073742167`) on **Fabric Loader `0.20.1`** with **Fabric API `0.164.1+26.4`**.
> This is an **experimental snapshot**, not a stable release. Most public Modrinth jars target stable releases and will **not** load on `26.4-snapshot-5` without an updated release or an audited local source port.

## Built-In Native Features (No Extra Jars Needed)
Before adding any Vanilla+ QoL mod, note that the following features are **already built natively** into `dev.convergence.CommunityEssentials` (server-side, designed for Java and Bedrock/iPad crossplay with no extra jars; live iPad verification pending):
- Right-click crop harvest & auto-replant (wheat, carrots, potatoes, beetroot, nether wart, cocoa)
- Synchronized double-door opening (iron doors remain redstone-only; sneak-click with empty hands opens one door)
- `/sort` (main inventory `9–35`), `/sort chest` (single/double chests and barrels), and `/quickstack` (6-block line-of-sight Terraria-style quick-stack)
- Private death coordinates, scaled portal-target `/coords`, `/coords death`, mode-scoped rate-limited `/coords share`, and persistent per-player `/qol` toggles

Do **not** install duplicate mods for crop right-click harvest, double-door sync, chest/inventory sorting, quick-stack, or death-coord chat announcements.

## Pinning & Approval Workflow (`server/dependencies.lock.json` & `server/runtime.lock.json`)
Bundled and downloaded server dependencies in InfinityCraft MC are pinned with exact **SHA-256** digests in `server/dependencies.lock.json` (with snapshot-5 local ports, licenses, and patches tracked under `compatibility/snapshot5/`). Private Easy Setup runtimes (CPython and Temurin JRE) are pinned separately in `server/runtime.lock.json`. Minecraft itself is downloaded by Fabric on first launch and is not redistributed in the repo.
1. **Never drop unpinned jars directly into the live server.**
2. Verify the mod actually declares compatibility with **`26.4-snapshot-5`** (or build/audit an explicit source port if open-source and licensed for redistribution) and test it in an isolated staging run + full GameTest suite.
3. Verify compatibility with our pinned crossplay stack (**Polymer**, **Floodgate**, **ViaFabric**, **ViaBackwards**, and **Geyser Standalone**).
4. Record the exact artifact path, upstream URL/version, license notice (update `server/THIRD_PARTY.md`), and SHA-256 digest in `server/dependencies.lock.json` before promoting to production.
5. Do **not** alter `server/dependencies.lock.json` until a mod has passed staging, crossplay, and owner sign-off.

## Server-Side Recommendations (Modrinth)

All entries below are **server-side** candidates to evaluate once `26.4-snapshot-5` (or the next stable Minecraft release we migrate to) builds are published. Verify exact Modrinth release tags before pinning.

| Mod (Modrinth) | Category | Why Evaluate | `26.4-snapshot-5` & Crossplay Notes |
|---|---|---|---|
| **Lithium** (`lithium`) | Performance | General server tick/AI/physics optimizations without altering vanilla gameplay rules. | Must match exact Minecraft snapshot internals (heavy Mixin target). Confirm no conflicts with Infinity custom combat, mode teleport, or Polymer mixins before pinning. |
| **FerriteCore** (`ferrite-core`) | Memory | Reduces RAM footprint of blockstate/model/NBT tables on small hosts. | Server-safe; wait for explicit `26.4` build and check startup memory + GameTest parity. |
| **Krypton** (`krypton`) | Network | Optimizes Netty compression, encryption, and packet handling. | Especially helpful alongside Geyser/ViaFabric; requires explicit `26.4` build and live Java + Bedrock handshake testing. |
| **Chunky** (`chunky`) | Worldgen | Controlled chunk pre-generation to reduce exploration lag spikes. | Safe server-only command tool; pin matching version and run only during maintenance or low load inside world borders. |
| **Clumps** (`clumps`) | Performance / QoL | Merges XP orbs into fewer entities to reduce lag near mob farms. | Purely server-side and Bedrock-friendly; confirm vanilla XP values stay identical and pin when `26.4` compatible. |
| **Let Me Despawn** (`lmd`) | Performance | Lets mobs that picked up items despawn properly (returning picked-up items), cutting entity buildup. | Server-side; test carefully alongside custom `AgentCompanions` and named/persistent entities so companions are never affected. |
| **PolyDecorations** (`polydecorations`) | Building / Decor | Adds decorative furniture, benches, signs, and props powered by **Polymer** (no client mod required). | Strongly depends on exact **Polymer** API version (`0.18.5-infinity-snapshot5+26.4-snapshot-5` is a local port). Confirm Geyser resource-pack mapping so Bedrock players see sensible visuals rather than missing textures. |
| **Universal Graves** (`universal-graves`) | Survival QoL | Polymer-backed player graves on death that keep items safe from despawn/lava. | Complements built-in private `/coords death` (which only logs coordinates). Verify exact Polymer port compatibility, **Hardcore** exclusion, and mode-separated inventory handling in `GameModes`. |
| **Ledger** (`ledger`) | Moderation / Audit | Block, container, and entity action logging with rollback and inspection for grief recovery. | Server-side; verify database storage path, snapshot compatibility, and that commands stay operator-only. |
| **GeyserFixes** (`geyserfixes`) | Crossplay | Mitigates specific Geyser/Bedrock edge cases (animations, inventory sync, collision quirks). | Only adopt specific fixes proven still necessary against our pinned **Geyser Standalone `2.11.3-b1248`** + **Floodgate `2.2.7-infinity-snapshot5`**; avoid overlapping fixes with `InfinityCreativeBridge`. |

## Client-Optional Java Edition Mods (Not Installed on Server)
Players connecting on **Java Edition** may install client-side mods locally without any change to the server or Bedrock crossplay. Server operators should remind players to match their Minecraft client version (`26.4-snapshot-5` or compatible ViaBackwards version) and avoid gameplay-altering client cheats.

- **Sodium** — High-FPS rendering replacement for vanilla OpenGL.
- **Iris Shaders** — Shader pack support built on Sodium.
- **Jade** — In-world HUD tooltip showing block/entity info (works server-side optionally, or client-only for vanilla data).
- **AppleSkin** — Displays food saturation and exhaustion values on the HUD. *Note:* needs server-side AppleSkin support to display exact saturation and exhaustion values accurately in multiplayer.
- **EMI** — Fast recipe and ingredient viewer for crafting planning.
- **Distant Horizons** — Level-of-detail (LOD) far terrain rendering (client-only cache; keep server view-distance balanced).
- **Simple Voice Chat** — Optional proximity voice chat. *Note:* requires an optional server mod + separate UDP port to actually relay audio; Bedrock/iPad clients cannot use the Java mod directly, so treat it as Java-only unless you run a separate voice bridge.
