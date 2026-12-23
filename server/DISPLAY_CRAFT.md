# DisplayCraft — Waxed & Invisible Item Frames and Armor Stand Pose Studio

A lightweight, server-side **Vanilla+** building mod for **Java Edition** and **Bedrock / iPad (Geyser + Floodgate)**. No client mod or extra resource pack is required (`DisplayCraft.java`, `DisplayCraftGameTests.java`, `DisplayCraftItemFrameMixin.java` in the repository source).

> **Testing status:** Automated headless Java GameTests are run on the server. Live Java client, Bedrock/Geyser client, and iPad touch layout testing have **not** yet been run for this feature.

## Java vs. Bedrock Compatibility (Geyser `2.11.3-b1248`)

| Feature | Java Edition | Bedrock / iPad (Geyser) | Notes |
|---|---|---|---|
| **Wax / Unwax Item Frames** | Supported | Supported | Server-side protection works identically for both clients. |
| **Invisible Item Frames** | **Supported** | **Java-only** | Pinned Geyser `2.11.3-b1248` maps Item Frames to Bedrock `minecraft:frame` / `minecraft:glow_frame` without translating the Java invisibility flag. Bedrock players are refused cleanly with zero durability loss when attempting to hide a frame. |
| **Armor Stand Arms & Base Plate** | Supported | Supported | Translated directly by Geyser (with bundled `GeyserIntegratedPack.mcpack`). |
| **Armor Stand 9-Pose Studio** | Supported | Supported | Translated with bundled `GeyserIntegratedPack.mcpack`; sneak + empty hand is touch-friendly. |

## Survival Interactions (Sneak + Use)

### Item Frames (Regular & Glow)
- **Sneak + Honeycomb** (plain, unrenamed): Wax a populated Item Frame (consumes 1 honeycomb). While waxed, frames block rotation, off-hand interaction, left-click/MC 26.4 spear attacks, projectiles, explosions, pistons, and player-initiated breaking of the attached supporting block until unwaxed.
- **Sneak + Axe**: Unwax a waxed Item Frame (uses standard vanilla `hurtAndBreak` in Survival/Hardcore, honoring Unbreaking and unbreakable custom axes; free in Creative).
- **Sneak + Shears** *(Java-only hide)*: Toggle a populated, unwaxed Item Frame between visible and invisible (uses standard vanilla `hurtAndBreak` in Survival/Hardcore; free in Creative). Refuses empty frames and unmanaged map-authored invisible frames with zero durability loss.
- **Empty-frame invariant:** Whenever a DisplayCraft-managed Item Frame becomes empty — via live removal (punch, spear, projectile, Adventure punch, `/item`) or entity-data/world reload — visibility is automatically restored and DisplayCraft tags are cleared, while protected (`Fixed: 1b`, invulnerable, foreign-tagged) and unrelated map-authored frames remain untouched across all live and load paths.

### Armor Stands
- **Sneak + Stick** (plain, unrenamed): Add arms to an Armor Stand (consumes 1 stick; refused if it already has arms).
- **Sneak + Shears**: Toggle the Armor Stand base plate on or off (standard vanilla `hurtAndBreak` in Survival/Hardcore; free in Creative).
- **Sneak + Empty Hand**: Cycle cleanly through all 9 built-in poses.

## Commands

All commands require `SURVIVAL`, `HARDCORE`, or `CREATIVE` in that mode's matching world (`ServerMenu.allowed`), non-Adventure, non-Spectator (Spectator interactions and commands stay silent), and within `5` blocks (unified closest-point distance, `COLLIDER` line-of-sight, loaded chunks, world border, and `mayInteract`). Mutating commands (and `/display reveal` empty-frame restoration) require no open menu screen or carried cursor. Survival/Hardcore require holding the matching tool in your main hand; Creative (`player.isCreative()`) is free.

| Command | Effect | Survival Tool |
|---|---|---|
| `/display` / `/display help` | Show interaction & command summary | None |
| `/display invisible` | Toggle visibility on the aimed unwaxed Item Frame (hiding is Java-only) | Shears |
| `/display wax` | Wax the aimed populated Item Frame | Plain Honeycomb (1 consumed) |
| `/display unwax` | Unwax the aimed waxed Item Frame | Any Axe |
| `/display reveal` | Privately highlight line-of-sight DisplayCraft-managed invisible Item Frames within `8` blocks (`GLOW` particles) and restore empty ones within `5` blocks (read-only highlight if a menu is open or cursor is occupied) | None |
| `/display arms` | Add arms to the aimed Armor Stand | Plain Stick (1 consumed) |
| `/display plate` | Toggle the aimed Armor Stand base plate | Shears |
| `/display pose [list\|next\|<name>]` | List, advance, or apply a pose with tab-completion (`default`, `attention`, `salute`, `wave`, `point`, `hero`, `guard`, `celebrate`, `sit`) | None |

## Safety & Protection Guarantees

- **Protected entity filter & external precedence:** Never modifies `Marker`, `Invisible`, `DisabledSlots != 0`, or invulnerable Armor Stands; never modifies `Fixed: 1b`, invulnerable, or custom-item Item Frames (`VanillaPlusCraft.custom` / `CreativeGearPicker.isPicker`, covering `Convergence` items, navigators, pickers, and all `CUSTOM_DATA` items); never modifies entities carrying any foreign scoreboard tag or unmanaged map-authored invisible frames. If another server feature, datapack, or operator marks an existing frame as protected (e.g., adds a foreign scoreboard tag or sets `Fixed: 1b`), external ownership takes precedence immediately and DisplayCraft yields all editing and wax enforcement on that frame.
- **Wax scope:** Blocks player clicks, spears, projectiles, explosions, pistons, and player-initiated breaking of the supporting block (`PlayerBlockBreakEvents.BEFORE`) until unwaxed. Environmental or non-player removal/displacement of the support block is outside the player break callback; the waxed frame remains suspended in place (`survives() == true`) until unwaxed. Damage types bypassing invulnerability (e.g., `/kill`, void) still apply.
- **Anti-grief & spatial guards:** Every targeted action verifies loaded chunks (`1e-7` boundary nudge), world border, `level.mayInteract(player, pos)` (plus the Item Frame's supporting block), unified `5.0`-block closest-point reach (including oblique/vertical aim angles), and `COLLIDER` line-of-sight (allowing upper-body/head sighting on Armor Stands over waist-high barriers like fences).
- **Particle privacy:** `/display reveal` sends `GLOW` particles only to the invoking player.

## Manual QA Checklist

1. On Java, place an Item Frame with a diamond, sneak-use Shears (confirm invisible), punch to pop out (confirm frame turns visible again and drops exactly 1 diamond).
2. On Java & Bedrock, wax a populated Item Frame with Honeycomb (confirm clicks, spears, arrows, explosions, pistons, and breaking the supporting block are blocked), then sneak-use an Axe to unwax.
3. On Bedrock / iPad, confirm hiding an Item Frame is refused cleanly with a clear Java-only message and zero durability loss.
4. On Java & Bedrock, test Armor Stand sneak-use Stick (arms added), Shears (base plate toggled), and empty hand (all 9 poses cycle cleanly).
5. Run `/display reveal` near populated and empty invisible frames with two players online; confirm particles appear only for the initiator and only unprotected empty frames become visible.
