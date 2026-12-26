# Warp Elevators

Classic OpenBlocks-style vertical wool elevators built entirely server-side for both Java and Bedrock (Geyser) clients—no client mod or resource pack required.

## Building an Elevator Shaft

1. Place any colored **Wool** block (`#minecraft:wool`, all 16 colors) directly on top of an **Iron Block**.
2. Place a matching **same-color Wool** block directly on top of another **Iron Block** in the exact same `(x, z)` column, **3 to 32 blocks** straight up or down (measured wool-to-wool).
3. Leave **2 clear, non-hazardous blocks** of headroom above each destination wool pad.

The Iron Block base prevents accidental teleports on ordinary wool floors or roofs while letting builders color-code adjacent shafts.

## Using Elevators

- **Go Up:** Stand on a pad and press **Jump**.
- **Go Down:** Stand on a pad and press **Sneak**.
- **Touch / Command Fallback:** `/elevator up` and `/elevator down` work while standing within `0.15` blocks of a pad's top face (helpful on Bedrock touch controls or accessibility setups).
- **Toggle Per Player:** `/elevator off` and `/elevator on` persist across reconnects in your player data (`warp_elevators_v1`, `format = 1`).
- **Inspect Current Pad:** `/elevator status` (or bare `/elevator`) displays your toggle state, the wool color beneath you, and the nearest reachable floor distances up and down.

## Safety & Rules

- Only active, alive players in **Survival**, **Hardcore**, or **Creative** (matching the dimension's Infinity mode) can use elevators.
- Adventure mode, Spectator mode, riding a vehicle, flying, elytra gliding, and sleeping are blocked.
- Destination linking enforces **loaded chunks only**, world-border bounds, `mayInteract` checks, and clear non-hazardous headroom. Solid blocks and hazards (lava, fire, soul fire, magma block, sweet berry bush, cactus, wither rose, powder snow, campfire, soul campfire) are safely skipped so the elevator looks for the next valid matching pad.
- A **12-tick cooldown** prevents double-bouncing when holding or rapidly toggling Jump/Sneak.
- Teleports preserve yaw/pitch, reset fall distance, clear vertical velocity, and give soft teleport/amethyst sound, portal/end-rod particles, and a concise action-bar message.
- Unknown or future-format `warp_elevators_v1` NBT compounds are preserved untouched rather than overwritten.

## Commands

| Command | Description |
| --- | --- |
| `/elevator` or `/elevator status` | Show toggle status and reachable UP/DOWN distances for the pad beneath you. |
| `/elevator up` | Warp up to the nearest safe matching pad within 3–32 blocks. |
| `/elevator down` | Warp down to the nearest safe matching pad within 3–32 blocks. |
| `/elevator on` | Enable warp elevators for your account (default). |
| `/elevator off` | Disable warp elevators for your account. |
