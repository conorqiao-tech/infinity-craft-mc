# Mob Lantern

Safe, server-side passive-mob and own-pet transport using a plain vanilla **Lantern** (`minecraft:lantern`) and `/carrier` commands. No client mod or custom resource pack is required; Java and Bedrock (Geyser) players share identical behavior.

## How to Use

1. **Capture a mob:** Hold a **plain vanilla Lantern** (no rename, enchantments, or custom components; normal stack size) in your main hand, **sneak** (`Shift`), and **use** (right-click) an eligible passive mob or your own pet within **4.5 blocks**.
   - You can carry **at most 1 mob** at a time.
   - The lantern is **not consumed**.
   - The mob is removed only after its NBT is completely serialized and verified.
   - A warm chime and `SOUL_FIRE_FLAME` / `ENCHANT` particles play on capture, with a short action-bar notice (`Captured <Name> • /carrier release`).

2. **Check status:**
   - `/carrier` or `/carrier status` shows the carried mob's sanitized display name, registry type, and saved game mode.

3. **Release a mob:**
   - Hold a plain vanilla Lantern in your main hand, **sneak**, and **use** a block (**excluding Note Blocks**, which stay reserved for `CanonLanterns`). The mob spawns in the adjacent clear face block.
   - Or run `/carrier release` to release into the first clear, safe spot 1–2 blocks in front of you (checking one block up for stepped terrain).
   - Release requires **2 clear, non-colliding, non-hazardous blocks** plus a non-hazardous floor and a clear entity bounding box (`noCollision`), avoiding lava, fire, soul fire, magma blocks, cactus, campfires, wither roses, sweet berry bushes, and powder snow.
   - Each release assigns a **brand-new UUID** so entity UUIDs never collide.
   - Saved carrier state is cleared **only after** `addFreshEntity` succeeds. If release fails or is obstructed, the carried mob remains safely stored.

## Eligibility Rules

- **Allowed passive mobs:** Villager, Cow, Mooshroom, Sheep, Pig, Chicken, Bee, Rabbit, Fox, Frog, Turtle, Axolotl, Goat, Panda, Sniffer, Armadillo.
- **Allay:** Only when main hand, offhand, and internal inventory are completely empty.
- **Horse, Donkey, Mule, Llama, Trader Llama, Camel:** Only when **not saddled**, **not armored / carpeted**, **not chested**, carrying **zero inventory items**, and (if tamed with a recorded owner) owned by you.
- **Pets (Wolf, Cat, Parrot):** Only if **untamed** or **owned by you** — you can never take another player's pet.
- **Forbidden:** Players, `AgentCompanions` helpers (`convergence_friend` / `infinity_agent`), hostile mobs (`Enemy`) and bosses, dead/dying/removed entities, vehicles carrying passengers, entities riding a vehicle, and leashed entities (unleash first).

## Mode Isolation & Persistence

- Enabled in **Survival**, **Hardcore**, and **Creative** when the player's active Infinity mode matches the current world mode, the player is alive, non-spectator, non-Adventure, active (`isCurrentPlayer`), allowed by `ServerMenu`, inside loaded chunks and the world border, and permitted by `mayInteract`.
- Carried mobs are stored per player in `GameModes.state(player)` under `mob_lantern_v1` (`format = 1`) with `mode`, `type`, sanitized `displayName` (≤ 28 code points), and stripped `entityTag` (transient tags `Pos`, `Motion`, `Rotation`, `UUID`, `Leash`, `Passengers`, `FallDistance`, and `PortalCooldown` are removed on both capture and release).
- **Strict mode isolation:** A mob captured in one mode (e.g. Survival) can only be released in that exact same mode. It cannot be smuggled into Creative or Hardcore.
- **Death / logout safety:** Carried mob data is intentionally preserved on death and logout in `GameModes.state(player)` so mobs are never lost.
- **Forward compatibility:** Unknown or future `format` versions (or malformed `mob_lantern_v1` compounds) are preserved untouched and never overwritten.

## Text & Interaction Safety

- Display names and action-bar overlays strip `§` formatting codes, C0/C1 control characters, and bidi/zero-width characters; display names are capped at 28 code points and action-bar overlays at 120 code points.
- `UseBlockCallback` explicitly skips `Blocks.NOTE_BLOCK` so `CanonLanterns` retains priority.
- Oversized stacks (`count > maxStackSize`) and custom/`convergence:*`/navigator items are rejected before any state mutation.
