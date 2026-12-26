# Elemental Forge original assets (explore.41)

The Elemental/Infinity armor, four relic icons and five rune-block tiles are original project artwork authored from blank RGBA canvases by `artwork/elemental41/generate.py`. Separate cuboids, UV mappings and item-specific attachables are authored in the same generator. Engine slot/joint names and the equipment atlas layout are compatibility contracts, not imported armor art. Existing PNG bytes are preserved. The explore.41 repair changes the original Bedrock armor model geometry only, separating coplanar surfaces that could flicker.

# Infinity Armor - texture credits

All armour, weapon, wing and inventory artwork in this pack is original work
created for Infinity Armor. Nothing is derived from, traced from, or copied
out of another mod or resource pack.

Earlier builds (v2.0.0 - v2.0.2) shipped artwork extracted from the Avaritia
project by SpitefulFox and TTFTCUTS. Those PNGs have been removed entirely and
replaced with the set described below, so this pack no longer redistributes
third-party artwork and the `avaritia_visor` texture has been renamed to
`infinity_visor`.

## The set

Palette: a void-black to indigo plate ramp, a violet rim light, a cyan energy
accent and a starlight white highlight, plus bronze/gold for weapon hafts.
Every piece uses one palette and one light source (top-left).

* Eight 16x16 inventory icons - helmet, chestplate, leggings, boots, sword,
  mace, spear, ingot. Previously these were split between 16x16 armour icons
  and 32x32 weapon icons in two unrelated colour schemes.
* Two 64x32 armour layers drawn against the vanilla humanoid UV boxes
  (head 0,0 8x8x8 - body 16,16 8x12x4 - arm 40,16 4x12x4 - leg 0,16 4x12x4).
* One 64x32 elytra sheet drawn against the vanilla elytra box
  (uv 22,0 size 10x20x2, so only x22-46 / y0-22 carries artwork). The previous
  wings texture filled the whole 64x32 canvas with diagonal stripes and
  rendered as a striped rectangle.
* One 64x32 visor overlay covering the helmet's front face only.

## v2.2.0 powered tools

The description above applies to the supplied custom PNG artwork, all retained unchanged. The four new tools reference Minecraft's built-in netherite tool models/textures with enchanted glint. Those assets belong to Mojang/Microsoft and are not copied into these archives. Bedrock aliases use the texture paths in [Mojang's vanilla atlas reference](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/textures/item_texture.json).

## v2.3.0 artwork

The four 16×16 Infinity block tiles and seven 32×32 icons for the totem, shield, bow, crossbow and arrow types were generated specifically for this expansion and cleaned for Minecraft's pixel scale. They are separate from the 24 original user-supplied PNGs, whose bytes remain unchanged. No Minecraft or third-party mod textures were copied for these new assets.

## v2.11 shared-server expansion

The six new building tiles, Creative wand icons, Aurora and Ember cosmetic armor icons and worn layers, and backpack satchel icon/worn back panel are original code-authored pixel art. Java uses the supplied equipment layers. Bedrock cosmetic armor and the backpack use dyed vanilla leather equipment to preserve native wearable controls; no third-party armor artwork is copied. The backpack is a flat textured back panel on Java and dyed leather clothing on Bedrock, rather than a separate 3D attachment.


## explore.15 helper robot skin

The playable 64 by 64 classic helper robot skin (`gemini-helper.png`) is a community appearance derived from the charcoal and silver-faced helper UV layout, carrying a centered four-pointed Google Gemini sparkle star (sky cyan, Gemini blue, indigo/violet, and starlight white center) with matching side ear trim. It is not an official Google avatar or endorsement. All earlier user-supplied PNGs remain byte-for-byte unchanged. The public Mojang-signed Minecraft texture property (`gemini-helper.json`, uploaded via MineSkin v2) is bundled without API keys or skin-service credentials. See `java/src/main/resources/assets/convergence/helpers/README.md` for asset details.

## explore.19 refreshed armor and gear

Convergence and Aurora each have a new original 128×64 humanoid/leggings atlas, packed from artwork made with the built-in image generation tool. Twenty-four generated inventory designs provide 25 matching 64×64 icons, including both wand variants. The original 24 user-supplied PNGs and their checksums are retained unchanged; new sibling assets are selected through equipment layers, Java item models and the Bedrock item atlas. The four powered tools now use custom artwork instead of vanilla netherite model references. Full custom worn artwork is used on pack-enabled Java. Bedrock keeps the existing native netherite, dyed-leather and elytra equipment controls; mapped tools and wands use the new icons. Native wearables/bow/crossbow/shield/totem/arrows retain native appearances on Bedrock. See `artwork/refresh19/README.md` in the source archive for generation prompts and UV packing details.

## explore.20 native Bedrock armor routing

The existing original refresh19 armor and icon PNGs are now also selected through native netherite/leather/elytra resource paths. No new third-party texture art is copied. Native dyed-leather rendering is retained. The elytra attachable references Minecraft's built-in wing/chest geometry, materials and flight animations, following [Mojang's native elytra example](https://github.com/Mojang/bedrock-samples/blob/main/resource_pack/attachables/elytra.json). The original files and texture checksum manifest remain unchanged.


## explore.27 original collection artwork

Four complete humanoid armor/backpack atlases, fresh registered gear sprites and all ten Infinity block tiles are mechanically packed from new built-in image generation artwork. No vanilla PNG was used as a source. The source atlas includes 42 motifs; 36 are registered gear icons and six are supplemental Studio art without new gameplay implementations. Original supplied PNGs and checksums remain unchanged. See `artwork/refresh27/README.md` and its UV/hash manifest. Static Bedrock armor selects custom identifiers; normal leather/netherite are not overridden. The established native elytra animation/geometry and shared wing artwork are retained.

## Armor42 original pixel art

The built-in image generation tool created the original five-set raster source retained at `artwork/armor42/source-sheet.png`, using the exact prompt in `artwork/armor42/prompt.txt`. No vanilla texture or other armor file was used as an input. `pack_art.py` mechanically crops and packs twenty item sprites and five opaque native UV atlases, with matching Java/Bedrock pixels. `manifest.json` and `validate.py` record and check source, prompt, packer, output hashes and active references. Historical source images and native Minecraft textures remain unchanged.
# Astral Wilds original artwork (explore.43)

Starshard Lantern, Riftspool and Keeper's Trowel icons were generated from an original art direction, then mechanically cropped, palette-packed and resized to pixel sprites. Source, exact prompt, packer, matching Java/Bedrock output checksums and provenance are in `artwork/astral43/`. Ordinary Minecraft artwork is unchanged. The item preview is a packed asset sheet, not a gameplay screenshot.

## Elemental relic redraws (explore.44)

The built-in image-generation tool independently authored four transparent
sources for Windstep, Firebrand, Tidecaller and Terra Gauntlet. Exact prompts
and original sources are in `artwork/relic44/`; no vanilla artwork or other item
image was used as input. Mechanical cropping, binary alpha, palette reduction
and nearest-neighbor scaling produce matching Java/Bedrock pixels. The manifest
and validator preserve source/output hashes and historical artwork. Previews
show actual packed sprites at inventory sizes, not captured gameplay.

## Infinity Landscape preview

Eighty paired Java and Bedrock block textures and eighteen paired item icons in `artwork/infinity-landscape/` are original, deterministic pixel art drawn from blank colors by the included generator. They do not reuse vanilla or third-party artwork. They are a standalone partial preview and are not included in the existing server packs.
