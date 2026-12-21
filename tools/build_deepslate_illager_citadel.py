#!/usr/bin/env python3
"""
Generate a deepslate-heavy Minecraft Bedrock Edition Illager Citadel (.mcstructure)
with custom loot chests/barrels, Pillager & Vindicator spawners, Ominous Banners,
and an underground secret treasure vault.

Includes a pure-Python uncompressed little-endian NBT encoder and independent
round-trip decoder/validator.
"""

from __future__ import annotations

import argparse
import hashlib
import os
import struct
from collections import Counter
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

SIZE_X = 33
SIZE_Y = 27
SIZE_Z = 33
VOLUME = SIZE_X * SIZE_Y * SIZE_Z  # 29403

# Bedrock 1.18.10 / 1.19 canonical block palette version (upgrades cleanly to 1.21+)
PALETTE_VERSION = 17959425

# NBT tag type IDs
TAG_END = 0
TAG_BYTE = 1
TAG_SHORT = 2
TAG_INT = 3
TAG_LONG = 4
TAG_FLOAT = 5
TAG_DOUBLE = 6
TAG_BYTE_ARRAY = 7
TAG_STRING = 8
TAG_LIST = 9
TAG_COMPOUND = 10
TAG_INT_ARRAY = 11
TAG_LONG_ARRAY = 12

# Verified Bedrock enchantment numeric IDs
ENCH_PROTECTION = 0
ENCH_SHARPNESS = 9
ENCH_LOOTING = 14
ENCH_EFFICIENCY = 15
ENCH_UNBREAKING = 17
ENCH_MENDING = 26
ENCH_MULTISHOT = 33
ENCH_PIERCING = 34
ENCH_QUICK_CHARGE = 35

VALID_ENCH_IDS = {
    ENCH_PROTECTION,
    ENCH_SHARPNESS,
    ENCH_LOOTING,
    ENCH_EFFICIENCY,
    ENCH_UNBREAKING,
    ENCH_MENDING,
    ENCH_MULTISHOT,
    ENCH_PIERCING,
    ENCH_QUICK_CHARGE,
}

# Direction helper constants (Bedrock facing_direction)
FACE_DOWN = 0
FACE_UP = 1
FACE_NORTH = 2  # -Z
FACE_SOUTH = 3  # +Z
FACE_WEST = 4   # -X
FACE_EAST = 5   # +X

# Stair weirdo_direction (direction of the stair's full-block high side)
STAIR_EAST = 0   # +X
STAIR_WEST = 1   # -X
STAIR_SOUTH = 2  # +Z
STAIR_NORTH = 3  # -Z

# Door / Gate / Grindstone / Anvil / Bell / Campfire direction
DIR_SOUTH = 0
DIR_WEST = 1
DIR_NORTH = 2
DIR_EAST = 3

# ---------------------------------------------------------------------------
# Typed NBT Representation (pure Python)
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class TagByte:
    value: int

    def __post_init__(self) -> None:
        if not (-128 <= self.value <= 127):
            raise ValueError(f"TagByte out of range: {self.value}")


@dataclass(frozen=True)
class TagShort:
    value: int

    def __post_init__(self) -> None:
        if not (-32768 <= self.value <= 32767):
            raise ValueError(f"TagShort out of range: {self.value}")


@dataclass(frozen=True)
class TagInt:
    value: int

    def __post_init__(self) -> None:
        if not (-2147483648 <= self.value <= 2147483647):
            raise ValueError(f"TagInt out of range: {self.value}")


@dataclass(frozen=True)
class TagLong:
    value: int


@dataclass(frozen=True)
class TagFloat:
    value: float


@dataclass(frozen=True)
class TagDouble:
    value: float


@dataclass(frozen=True)
class TagString:
    value: str


@dataclass(frozen=True)
class TagByteArray:
    value: bytes


@dataclass(frozen=True)
class TagIntArray:
    value: Tuple[int, ...]


@dataclass(frozen=True)
class TagLongArray:
    value: Tuple[int, ...]


class TagList:
    def __init__(self, elem_type: int, items: List[Any]):
        self.elem_type = elem_type
        self.items = list(items)


class TagCompound:
    def __init__(self, mapping: Optional[Dict[str, Any]] = None):
        self.data: Dict[str, Any] = dict(mapping) if mapping else {}

    def __getitem__(self, key: str) -> Any:
        return self.data[key]

    def __setitem__(self, key: str, value: Any) -> None:
        self.data[key] = value

    def __contains__(self, key: object) -> bool:
        return key in self.data

    def items(self):
        return self.data.items()

    def get(self, key: str, default: Any = None) -> Any:
        return self.data.get(key, default)


def _tag_type(val: Any) -> int:
    if isinstance(val, TagByte):
        return TAG_BYTE
    if isinstance(val, TagShort):
        return TAG_SHORT
    if isinstance(val, TagInt):
        return TAG_INT
    if isinstance(val, TagLong):
        return TAG_LONG
    if isinstance(val, TagFloat):
        return TAG_FLOAT
    if isinstance(val, TagDouble):
        return TAG_DOUBLE
    if isinstance(val, TagByteArray):
        return TAG_BYTE_ARRAY
    if isinstance(val, TagString):
        return TAG_STRING
    if isinstance(val, TagList):
        return TAG_LIST
    if isinstance(val, TagCompound):
        return TAG_COMPOUND
    if isinstance(val, TagIntArray):
        return TAG_INT_ARRAY
    if isinstance(val, TagLongArray):
        return TAG_LONG_ARRAY
    raise TypeError(f"Unsupported NBT value type: {type(val).__name__}")


def _write_string(buf: bytearray, s: str) -> None:
    enc = s.encode("utf-8")
    if len(enc) > 65535:
        raise ValueError(f"NBT string too long: {len(enc)} bytes")
    buf += struct.pack("<H", len(enc))
    buf += enc


def _write_payload(buf: bytearray, val: Any, tid: int) -> None:
    if tid == TAG_BYTE:
        buf += struct.pack("<b", val.value)
    elif tid == TAG_SHORT:
        buf += struct.pack("<h", val.value)
    elif tid == TAG_INT:
        buf += struct.pack("<i", val.value)
    elif tid == TAG_LONG:
        buf += struct.pack("<q", val.value)
    elif tid == TAG_FLOAT:
        buf += struct.pack("<f", val.value)
    elif tid == TAG_DOUBLE:
        buf += struct.pack("<d", val.value)
    elif tid == TAG_BYTE_ARRAY:
        buf += struct.pack("<i", len(val.value))
        buf += val.value
    elif tid == TAG_STRING:
        _write_string(buf, val.value)
    elif tid == TAG_LIST:
        buf += struct.pack("<Bi", val.elem_type, len(val.items))
        for item in val.items:
            if _tag_type(item) != val.elem_type:
                raise TypeError(
                    f"TagList element type mismatch: expected {val.elem_type}, got {_tag_type(item)}"
                )
            _write_payload(buf, item, val.elem_type)
    elif tid == TAG_COMPOUND:
        for k, v in val.items():
            child_tid = _tag_type(v)
            buf += struct.pack("<B", child_tid)
            _write_string(buf, k)
            _write_payload(buf, v, child_tid)
        buf += struct.pack("<B", TAG_END)
    elif tid == TAG_INT_ARRAY:
        buf += struct.pack("<i", len(val.value))
        if val.value:
            buf += struct.pack(f"<{len(val.value)}i", *val.value)
    elif tid == TAG_LONG_ARRAY:
        buf += struct.pack("<i", len(val.value))
        if val.value:
            buf += struct.pack(f"<{len(val.value)}q", *val.value)
    else:
        raise ValueError(f"Unknown NBT tag type: {tid}")


def encode_nbt_le(root: TagCompound, root_name: str = "") -> bytes:
    buf = bytearray()
    buf += struct.pack("<B", TAG_COMPOUND)
    _write_string(buf, root_name)
    _write_payload(buf, root, TAG_COMPOUND)
    return bytes(buf)


class NBTReader:
    """Independent little-endian uncompressed NBT decoder."""

    def __init__(self, data: bytes):
        self.data = data
        self.pos = 0

    def _read(self, n: int) -> bytes:
        end = self.pos + n
        if end > len(self.data):
            raise EOFError(f"Truncated NBT at offset {self.pos} (need {n}, have {len(self.data) - self.pos})")
        chunk = self.data[self.pos:end]
        self.pos = end
        return chunk

    def _read_u8(self) -> int:
        return struct.unpack("<B", self._read(1))[0]

    def _read_string(self) -> str:
        length = struct.unpack("<H", self._read(2))[0]
        return self._read(length).decode("utf-8")

    def _read_payload(self, tid: int) -> Any:
        if tid == TAG_BYTE:
            return TagByte(struct.unpack("<b", self._read(1))[0])
        if tid == TAG_SHORT:
            return TagShort(struct.unpack("<h", self._read(2))[0])
        if tid == TAG_INT:
            return TagInt(struct.unpack("<i", self._read(4))[0])
        if tid == TAG_LONG:
            return TagLong(struct.unpack("<q", self._read(8))[0])
        if tid == TAG_FLOAT:
            return TagFloat(struct.unpack("<f", self._read(4))[0])
        if tid == TAG_DOUBLE:
            return TagDouble(struct.unpack("<d", self._read(8))[0])
        if tid == TAG_BYTE_ARRAY:
            length = struct.unpack("<i", self._read(4))[0]
            if length < 0:
                raise ValueError(f"Negative byte array length: {length}")
            return TagByteArray(self._read(length))
        if tid == TAG_STRING:
            return TagString(self._read_string())
        if tid == TAG_LIST:
            elem_type, length = struct.unpack("<Bi", self._read(5))
            if length < 0:
                raise ValueError(f"Negative list length: {length}")
            items = [self._read_payload(elem_type) for _ in range(length)]
            return TagList(elem_type, items)
        if tid == TAG_COMPOUND:
            comp = TagCompound()
            while True:
                child_tid = self._read_u8()
                if child_tid == TAG_END:
                    break
                name = self._read_string()
                comp[name] = self._read_payload(child_tid)
            return comp
        if tid == TAG_INT_ARRAY:
            length = struct.unpack("<i", self._read(4))[0]
            if length < 0:
                raise ValueError(f"Negative int array length: {length}")
            vals = struct.unpack(f"<{length}i", self._read(4 * length)) if length else ()
            return TagIntArray(vals)
        if tid == TAG_LONG_ARRAY:
            length = struct.unpack("<i", self._read(4))[0]
            if length < 0:
                raise ValueError(f"Negative long array length: {length}")
            vals = struct.unpack(f"<{length}q", self._read(8 * length)) if length else ()
            return TagLongArray(vals)
        raise ValueError(f"Unknown NBT tag id {tid} at offset {self.pos - 1}")

    def read_root(self) -> Tuple[str, TagCompound, int]:
        tid = self._read_u8()
        if tid != TAG_COMPOUND:
            raise ValueError(f"Expected root TAG_COMPOUND (10), got {tid}")
        name = self._read_string()
        root = self._read_payload(TAG_COMPOUND)
        trailing = len(self.data) - self.pos
        return name, root, trailing


# ---------------------------------------------------------------------------
# Block & Block Entity Helpers
# ---------------------------------------------------------------------------


def flat_index(x: int, y: int, z: int) -> int:
    return (x * SIZE_Y * SIZE_Z) + (y * SIZE_Z) + z


def unflatten_index(idx: int) -> Tuple[int, int, int]:
    x = idx // (SIZE_Y * SIZE_Z)
    y = (idx // SIZE_Z) % SIZE_Y
    z = idx % SIZE_Z
    return x, y, z


def _state_key(name: str, states: Dict[str, Any]) -> Tuple[str, Tuple[Tuple[str, str, Any], ...]]:
    items = []
    for k in sorted(states.keys()):
        v = states[k]
        items.append((k, type(v).__name__, v.value))
    return (name, tuple(items))


def det_hash(x: int, y: int, z: int, salt: int = 0) -> int:
    raw = struct.pack("<iiii", x, y, z, salt)
    return int.from_bytes(hashlib.blake2b(raw, digest_size=4).digest(), "little")


def make_item(
    slot: int,
    name: str,
    count: int = 1,
    damage: int = 0,
    ench: Optional[List[Tuple[int, int]]] = None,
    display_name: Optional[str] = None,
) -> TagCompound:
    item = TagCompound({
        "Slot": TagByte(slot),
        "Name": TagString(name),
        "Count": TagByte(count),
        "Damage": TagShort(damage),
        "WasPickedUp": TagByte(0),
    })
    if ench or display_name is not None:
        tag = TagCompound()
        tag["Damage"] = TagInt(damage)
        if ench:
            tag["ench"] = TagList(
                TAG_COMPOUND,
                [
                    TagCompound({"id": TagShort(eid), "lvl": TagShort(lvl)})
                    for eid, lvl in ench
                ],
            )
        if display_name is not None:
            tag["display"] = TagCompound({"Name": TagString(display_name)})
        item["tag"] = tag
    return item


def make_container_be(be_id: str, x: int, y: int, z: int, items: List[TagCompound]) -> TagCompound:
    return TagCompound({
        "id": TagString(be_id),
        "x": TagInt(x),
        "y": TagInt(y),
        "z": TagInt(z),
        "isMovable": TagByte(1),
        "Items": TagList(TAG_COMPOUND, items),
    })


def make_spawner_be(x: int, y: int, z: int, entity_id: str) -> TagCompound:
    return TagCompound({
        "id": TagString("MobSpawner"),
        "x": TagInt(x),
        "y": TagInt(y),
        "z": TagInt(z),
        "isMovable": TagByte(1),
        "EntityIdentifier": TagString(entity_id),
        "Delay": TagShort(20),
        "MinSpawnDelay": TagShort(200),
        "MaxSpawnDelay": TagShort(800),
        "SpawnCount": TagShort(2),
        "MaxNearbyEntities": TagShort(6),
        "RequiredPlayerRange": TagShort(16),
        "SpawnRange": TagShort(4),
    })


def make_ominous_banner_be(x: int, y: int, z: int) -> TagCompound:
    patterns = [
        (6, "mr"),  # cyan rhombus
        (7, "bs"),  # light gray base stripe
        (8, "cs"),  # gray center stripe
        (7, "bo"),  # light gray border
        (0, "ms"),  # black middle stripe
        (7, "hh"),  # light gray half horizontal top
        (7, "mc"),  # light gray middle circle
        (0, "bo"),  # black border
    ]
    return TagCompound({
        "id": TagString("Banner"),
        "x": TagInt(x),
        "y": TagInt(y),
        "z": TagInt(z),
        "isMovable": TagByte(1),
        "Base": TagInt(7),
        "Type": TagInt(1),
        "Patterns": TagList(
            TAG_COMPOUND,
            [
                TagCompound({"Color": TagInt(color), "Pattern": TagString(code)})
                for color, code in patterns
            ],
        ),
    })


# ---------------------------------------------------------------------------
# Structure Canvas
# ---------------------------------------------------------------------------

NON_CONNECTING_WALL_BLOCKS = {
    "minecraft:air",
    "minecraft:torch",
    "minecraft:soul_torch",
    "minecraft:lantern",
    "minecraft:soul_lantern",
    "minecraft:campfire",
    "minecraft:soul_campfire",
    "minecraft:carpet",
    "minecraft:standing_banner",
    "minecraft:wall_banner",
    "minecraft:ladder",
    "minecraft:chain",
    "minecraft:web",
    "minecraft:bell",
    "minecraft:dark_oak_trapdoor",
    "minecraft:dark_oak_fence_gate",
    "minecraft:chest",
    "minecraft:brewing_stand",
    "minecraft:enchanting_table",
    "minecraft:cauldron",
    "minecraft:anvil",
    "minecraft:grindstone",
    "minecraft:deepslate_brick_slab",
    "minecraft:deepslate_tile_slab",
    "minecraft:polished_deepslate_slab",
    "minecraft:cobbled_deepslate_slab",
    "minecraft:dark_oak_door",
    "minecraft:iron_door",
}

WALL_BLOCK_NAMES = {
    "minecraft:deepslate_brick_wall",
    "minecraft:cobbled_deepslate_wall",
}

SLAB_BLOCK_NAMES = {
    "minecraft:deepslate_brick_slab",
    "minecraft:deepslate_tile_slab",
    "minecraft:polished_deepslate_slab",
    "minecraft:cobbled_deepslate_slab",
}

STAIR_BLOCK_NAMES = {
    "minecraft:deepslate_brick_stairs",
    "minecraft:deepslate_tile_stairs",
    "minecraft:polished_deepslate_stairs",
    "minecraft:cobbled_deepslate_stairs",
    "minecraft:dark_oak_stairs",
}


class StructureBuilder:
    def __init__(self, sx: int = SIZE_X, sy: int = SIZE_Y, sz: int = SIZE_Z):
        self.sx = sx
        self.sy = sy
        self.sz = sz
        air = ("minecraft:air", {})
        self.grid: List[Tuple[str, Dict[str, Any]]] = [air] * (sx * sy * sz)
        self.block_entities: Dict[int, TagCompound] = {}

    def in_bounds(self, x: int, y: int, z: int) -> bool:
        return 0 <= x < self.sx and 0 <= y < self.sy and 0 <= z < self.sz

    def set(self, x: int, y: int, z: int, name: str, states: Optional[Dict[str, Any]] = None) -> None:
        if not self.in_bounds(x, y, z):
            raise IndexError(f"Out of bounds set: ({x}, {y}, {z})")
        idx = flat_index(x, y, z)
        self.grid[idx] = (name, dict(states) if states else {})
        # Remove stale block entity if block is overwritten
        if idx in self.block_entities:
            expected_id = self.block_entities[idx]["id"].value
            if not (
                (expected_id == "Chest" and name == "minecraft:chest")
                or (expected_id == "Barrel" and name == "minecraft:barrel")
                or (expected_id == "MobSpawner" and name == "minecraft:mob_spawner")
                or (expected_id == "Banner" and name in ("minecraft:standing_banner", "minecraft:wall_banner"))
            ):
                del self.block_entities[idx]

    def get(self, x: int, y: int, z: int) -> Tuple[str, Dict[str, Any]]:
        if not self.in_bounds(x, y, z):
            return ("minecraft:air", {})
        return self.grid[flat_index(x, y, z)]

    def fill(
        self,
        x1: int,
        y1: int,
        z1: int,
        x2: int,
        y2: int,
        z2: int,
        name: str,
        states: Optional[Dict[str, Any]] = None,
    ) -> None:
        xa, xb = min(x1, x2), max(x1, x2)
        ya, yb = min(y1, y2), max(y1, y2)
        za, zb = min(z1, z2), max(z1, z2)
        for x in range(xa, xb + 1):
            for y in range(ya, yb + 1):
                for z in range(za, zb + 1):
                    self.set(x, y, z, name, states)

    def fill_fn(self, x1: int, y1: int, z1: int, x2: int, y2: int, z2: int, fn) -> None:
        xa, xb = min(x1, x2), max(x1, x2)
        ya, yb = min(y1, y2), max(y1, y2)
        za, zb = min(z1, z2), max(z1, z2)
        for x in range(xa, xb + 1):
            for y in range(ya, yb + 1):
                for z in range(za, zb + 1):
                    name, states = fn(x, y, z)
                    self.set(x, y, z, name, states)

    def air(self, x1: int, y1: int, z1: int, x2: int, y2: int, z2: int) -> None:
        self.fill(x1, y1, z1, x2, y2, z2, "minecraft:air")

    # Block helpers (all verified for Bedrock version 17959425)
    def weathered_bricks(self, x: int, y: int, z: int) -> Tuple[str, Dict[str, Any]]:
        h = det_hash(x, y, z, 11) % 100
        if h < 66:
            return ("minecraft:deepslate_bricks", {})
        if h < 86:
            return ("minecraft:cracked_deepslate_bricks", {})
        return ("minecraft:cobbled_deepslate", {})

    def weathered_tiles(self, x: int, y: int, z: int) -> Tuple[str, Dict[str, Any]]:
        h = det_hash(x, y, z, 23) % 100
        if h < 72:
            return ("minecraft:deepslate_tiles", {})
        if h < 90:
            return ("minecraft:cracked_deepslate_tiles", {})
        return ("minecraft:polished_deepslate", {})

    def foundation_stone(self, x: int, y: int, z: int) -> Tuple[str, Dict[str, Any]]:
        h = det_hash(x, y, z, 37) % 100
        if h < 55:
            return ("minecraft:cobbled_deepslate", {})
        if h < 85:
            return ("minecraft:deepslate", {"pillar_axis": TagString("y")})
        return ("minecraft:tuff", {})

    def set_stair(self, x: int, y: int, z: int, name: str, weirdo_dir: int, upside_down: int = 0) -> None:
        self.set(x, y, z, name, {
            "weirdo_direction": TagInt(weirdo_dir),
            "upside_down_bit": TagByte(upside_down),
        })

    def set_slab(self, x: int, y: int, z: int, name: str, top_slot: int = 0) -> None:
        self.set(x, y, z, name, {"top_slot_bit": TagByte(top_slot)})

    def set_wall(self, x: int, y: int, z: int, name: str = "minecraft:deepslate_brick_wall") -> None:
        self.set(x, y, z, name, {
            "wall_connection_type_east": TagString("none"),
            "wall_connection_type_north": TagString("none"),
            "wall_connection_type_south": TagString("none"),
            "wall_connection_type_west": TagString("none"),
            "wall_post_bit": TagByte(1),
        })

    def set_log(self, x: int, y: int, z: int, axis: str = "y") -> None:
        self.set(x, y, z, "minecraft:log2", {
            "new_log_type": TagString("dark_oak"),
            "pillar_axis": TagString(axis),
        })

    def set_planks(self, x: int, y: int, z: int) -> None:
        self.set(x, y, z, "minecraft:planks", {"wood_type": TagString("dark_oak")})

    def set_door(self, x: int, y: int, z: int, name: str, direction: int, hinge: int = 0, open_bit: int = 0) -> None:
        self.set(x, y, z, name, {
            "direction": TagInt(direction),
            "door_hinge_bit": TagByte(hinge),
            "open_bit": TagByte(open_bit),
            "upper_block_bit": TagByte(0),
        })
        self.set(x, y + 1, z, name, {
            "direction": TagInt(direction),
            "door_hinge_bit": TagByte(hinge),
            "open_bit": TagByte(open_bit),
            "upper_block_bit": TagByte(1),
        })

    def set_trapdoor(self, x: int, y: int, z: int, direction: int = 3, open_bit: int = 0, upside_down: int = 1) -> None:
        self.set(x, y, z, "minecraft:dark_oak_trapdoor", {
            "direction": TagInt(direction),
            "open_bit": TagByte(open_bit),
            "upside_down_bit": TagByte(upside_down),
        })

    def set_ladder(self, x: int, y: int, z: int, facing: int) -> None:
        self.set(x, y, z, "minecraft:ladder", {"facing_direction": TagInt(facing)})

    def set_lantern(self, x: int, y: int, z: int, soul: bool = False, hanging: int = 0) -> None:
        name = "minecraft:soul_lantern" if soul else "minecraft:lantern"
        self.set(x, y, z, name, {"hanging": TagByte(hanging)})

    def set_chest(self, x: int, y: int, z: int, facing: int, items: List[TagCompound]) -> None:
        self.set(x, y, z, "minecraft:chest", {"facing_direction": TagInt(facing)})
        self.block_entities[flat_index(x, y, z)] = make_container_be("Chest", x, y, z, items)

    def set_barrel(self, x: int, y: int, z: int, facing: int, items: List[TagCompound]) -> None:
        self.set(x, y, z, "minecraft:barrel", {
            "facing_direction": TagInt(facing),
            "open_bit": TagByte(0),
        })
        self.block_entities[flat_index(x, y, z)] = make_container_be("Barrel", x, y, z, items)

    def set_spawner(self, x: int, y: int, z: int, entity_id: str) -> None:
        self.set(x, y, z, "minecraft:mob_spawner", {})
        self.block_entities[flat_index(x, y, z)] = make_spawner_be(x, y, z, entity_id)

    def set_wall_banner(self, x: int, y: int, z: int, facing: int) -> None:
        self.set(x, y, z, "minecraft:wall_banner", {"facing_direction": TagInt(facing)})
        self.block_entities[flat_index(x, y, z)] = make_ominous_banner_be(x, y, z)

    def set_standing_banner(self, x: int, y: int, z: int, rotation: int) -> None:
        self.set(x, y, z, "minecraft:standing_banner", {"ground_sign_direction": TagInt(rotation)})
        self.block_entities[flat_index(x, y, z)] = make_ominous_banner_be(x, y, z)

    def _connects_wall(self, x: int, y: int, z: int) -> bool:
        if not self.in_bounds(x, y, z):
            return False
        name, _ = self.get(x, y, z)
        if name in NON_CONNECTING_WALL_BLOCKS:
            return False
        if name in STAIR_BLOCK_NAMES:
            return False
        return True

    def compute_wall_connections(self) -> None:
        dirs = [
            ("east", 1, 0, 0),
            ("west", -1, 0, 0),
            ("south", 0, 0, 1),
            ("north", 0, 0, -1),
        ]
        for x in range(self.sx):
            for y in range(self.sy):
                for z in range(self.sz):
                    name, _ = self.get(x, y, z)
                    if name not in WALL_BLOCK_NAMES:
                        continue
                    above_name, _ = self.get(x, y + 1, z)
                    above_solid = (
                        above_name not in ("minecraft:air", "minecraft:torch", "minecraft:soul_torch")
                        and above_name not in WALL_BLOCK_NAMES
                    )
                    conn: Dict[str, str] = {}
                    connected_count = 0
                    for dname, dx, dy, dz in dirs:
                        if self._connects_wall(x + dx, y + dy, z + dz):
                            conn[dname] = "tall" if above_solid else "short"
                            connected_count += 1
                        else:
                            conn[dname] = "none"
                    straight_ew = conn["east"] != "none" and conn["west"] != "none" and conn["north"] == "none" and conn["south"] == "none"
                    straight_ns = conn["north"] != "none" and conn["south"] != "none" and conn["east"] == "none" and conn["west"] == "none"
                    above_is_nonair = above_name != "minecraft:air"
                    post = 1 if (above_is_nonair or not (straight_ew or straight_ns) or connected_count == 0) else 0
                    self.grid[flat_index(x, y, z)] = (
                        name,
                        {
                            "wall_connection_type_east": TagString(conn["east"]),
                            "wall_connection_type_north": TagString(conn["north"]),
                            "wall_connection_type_south": TagString(conn["south"]),
                            "wall_connection_type_west": TagString(conn["west"]),
                            "wall_post_bit": TagByte(post),
                        },
                    )

    def to_mcstructure_nbt(self) -> TagCompound:
        palette_map: Dict[Tuple[str, Tuple[Tuple[str, str, Any], ...]], int] = {}
        block_palette: List[TagCompound] = []
        primary_indices: List[int] = []

        for name, states in self.grid:
            key = _state_key(name, states)
            pid = palette_map.get(key)
            if pid is None:
                pid = len(block_palette)
                palette_map[key] = pid
                block_palette.append(
                    TagCompound({
                        "name": TagString(name),
                        "states": TagCompound(states),
                        "version": TagInt(PALETTE_VERSION),
                    })
                )
            primary_indices.append(pid)

        secondary_indices = [-1] * len(self.grid)

        block_pos_data = TagCompound()
        for idx in sorted(self.block_entities.keys()):
            block_pos_data[str(idx)] = TagCompound({
                "block_entity_data": self.block_entities[idx]
            })

        return TagCompound({
            "format_version": TagInt(1),
            "size": TagList(TAG_INT, [TagInt(self.sx), TagInt(self.sy), TagInt(self.sz)]),
            "structure_world_origin": TagList(TAG_INT, [TagInt(0), TagInt(0), TagInt(0)]),
            "structure": TagCompound({
                "block_indices": TagList(
                    TAG_LIST,
                    [
                        TagList(TAG_INT, [TagInt(i) for i in primary_indices]),
                        TagList(TAG_INT, [TagInt(i) for i in secondary_indices]),
                    ],
                ),
                "entities": TagList(TAG_COMPOUND, []),
                "palette": TagCompound({
                    "default": TagCompound({
                        "block_palette": TagList(TAG_COMPOUND, block_palette),
                        "block_position_data": block_pos_data,
                    })
                }),
            }),
        })


# ---------------------------------------------------------------------------
# Loot Definitions
# ---------------------------------------------------------------------------


def build_loot_tables() -> Dict[str, List[TagCompound]]:
    return {
        "vault_sovereign": [
            make_item(
                0, "minecraft:diamond_sword", 1,
                ench=[(ENCH_SHARPNESS, 5), (ENCH_UNBREAKING, 3), (ENCH_LOOTING, 3), (ENCH_MENDING, 1)],
                display_name="§5Deepslate Sovereign Blade",
            ),
            make_item(
                1, "minecraft:diamond_axe", 1,
                ench=[(ENCH_SHARPNESS, 4), (ENCH_EFFICIENCY, 4), (ENCH_UNBREAKING, 3)],
                display_name="§cRavager Breaker",
            ),
            make_item(2, "minecraft:totem_of_undying", 1),
            make_item(3, "minecraft:totem_of_undying", 1),
            make_item(4, "minecraft:enchanted_golden_apple", 2),
            make_item(5, "minecraft:golden_apple", 8),
            make_item(6, "minecraft:emerald_block", 4),
            make_item(7, "minecraft:diamond", 12),
            make_item(8, "minecraft:netherite_scrap", 3),
            make_item(9, "minecraft:experience_bottle", 24),
            make_item(10, "minecraft:shield", 1, ench=[(ENCH_UNBREAKING, 3), (ENCH_MENDING, 1)]),
            make_item(11, "minecraft:golden_carrot", 16),
            make_item(12, "minecraft:obsidian", 12),
            make_item(13, "minecraft:deepslate_bricks", 32),
        ],
        "vault_aegis": [
            make_item(
                0, "minecraft:diamond_helmet", 1,
                ench=[(ENCH_PROTECTION, 4), (ENCH_UNBREAKING, 3), (ENCH_MENDING, 1)],
            ),
            make_item(
                1, "minecraft:diamond_chestplate", 1,
                ench=[(ENCH_PROTECTION, 4), (ENCH_UNBREAKING, 3), (ENCH_MENDING, 1)],
            ),
            make_item(
                2, "minecraft:diamond_leggings", 1,
                ench=[(ENCH_PROTECTION, 4), (ENCH_UNBREAKING, 3)],
            ),
            make_item(
                3, "minecraft:diamond_boots", 1,
                ench=[(ENCH_PROTECTION, 4), (ENCH_UNBREAKING, 3), (ENCH_MENDING, 1)],
            ),
            make_item(4, "minecraft:shield", 1, ench=[(ENCH_UNBREAKING, 3)]),
            make_item(5, "minecraft:golden_apple", 6),
            make_item(6, "minecraft:emerald", 32),
            make_item(7, "minecraft:gold_ingot", 24),
            make_item(8, "minecraft:iron_ingot", 32),
            make_item(9, "minecraft:diamond", 8),
            make_item(10, "minecraft:crying_obsidian", 8),
            make_item(11, "minecraft:cooked_beef", 24),
            make_item(12, "minecraft:arrow", 64),
        ],
        "vault_reliquary": [
            make_item(0, "minecraft:netherite_ingot", 2),
            make_item(1, "minecraft:netherite_scrap", 4),
            make_item(2, "minecraft:diamond", 18),
            make_item(3, "minecraft:emerald_block", 6),
            make_item(4, "minecraft:gold_block", 4),
            make_item(5, "minecraft:totem_of_undying", 1),
            make_item(6, "minecraft:enchanted_golden_apple", 3),
            make_item(
                7, "minecraft:crossbow", 1,
                ench=[(ENCH_PIERCING, 4), (ENCH_QUICK_CHARGE, 3), (ENCH_UNBREAKING, 3), (ENCH_MENDING, 1)],
                display_name="§6Captain's Piercer",
            ),
            make_item(8, "minecraft:enchanted_book", 1, ench=[(ENCH_MENDING, 1)]),
            make_item(9, "minecraft:enchanted_book", 1, ench=[(ENCH_SHARPNESS, 5)]),
            make_item(10, "minecraft:enchanted_book", 1, ench=[(ENCH_PROTECTION, 4)]),
            make_item(11, "minecraft:experience_bottle", 32),
            make_item(12, "minecraft:ender_pearl", 12),
            make_item(13, "minecraft:diamond_horse_armor", 1),
            make_item(14, "minecraft:saddle", 1),
            make_item(15, "minecraft:name_tag", 3),
            make_item(16, "minecraft:arrow", 64),
            make_item(17, "minecraft:saddle", 1),
        ],
        "vault_demolition": [
            make_item(0, "minecraft:tnt", 24),
            make_item(1, "minecraft:flint_and_steel", 1),
            make_item(2, "minecraft:obsidian", 16),
            make_item(3, "minecraft:crying_obsidian", 12),
            make_item(4, "minecraft:ender_pearl", 8),
            make_item(5, "minecraft:gunpowder", 32),
            make_item(6, "minecraft:redstone", 32),
            make_item(7, "minecraft:cobbled_deepslate", 64),
            make_item(8, "minecraft:deepslate_tiles", 32),
            make_item(9, "minecraft:flint_and_steel", 1),
        ],
        "vault_hoard": [
            make_item(0, "minecraft:emerald", 48),
            make_item(1, "minecraft:diamond", 6),
            make_item(2, "minecraft:gold_ingot", 32),
            make_item(3, "minecraft:iron_ingot", 40),
            make_item(4, "minecraft:diamond_horse_armor", 1),
            make_item(5, "minecraft:saddle", 1),
            make_item(6, "minecraft:name_tag", 2),
            make_item(7, "minecraft:gilded_blackstone", 12),
            make_item(8, "minecraft:chiseled_deepslate", 16),
            make_item(9, "minecraft:deepslate_bricks", 48),
        ],
        "hall_pillager": [
            make_item(0, "minecraft:crossbow", 1, ench=[(ENCH_QUICK_CHARGE, 2), (ENCH_UNBREAKING, 2)]),
            make_item(1, "minecraft:arrow", 48),
            make_item(2, "minecraft:iron_sword", 1, ench=[(ENCH_SHARPNESS, 2)]),
            make_item(3, "minecraft:shield", 1),
            make_item(4, "minecraft:iron_chestplate", 1),
            make_item(5, "minecraft:iron_helmet", 1),
            make_item(6, "minecraft:emerald", 14),
            make_item(7, "minecraft:bread", 16),
            make_item(8, "minecraft:cooked_beef", 12),
        ],
        "hall_vindicator": [
            make_item(
                0, "minecraft:iron_axe", 1,
                ench=[(ENCH_SHARPNESS, 4), (ENCH_UNBREAKING, 3)],
                display_name="§cVindicator's Cleaver",
            ),
            make_item(1, "minecraft:crossbow", 1, ench=[(ENCH_PIERCING, 3)]),
            make_item(2, "minecraft:arrow", 36),
            make_item(3, "minecraft:iron_leggings", 1, ench=[(ENCH_PROTECTION, 2)]),
            make_item(4, "minecraft:iron_boots", 1, ench=[(ENCH_PROTECTION, 2)]),
            make_item(5, "minecraft:golden_apple", 3),
            make_item(6, "minecraft:emerald", 20),
            make_item(7, "minecraft:gold_ingot", 10),
        ],
        "war_room_commander": [
            make_item(
                0, "minecraft:crossbow", 1,
                ench=[(ENCH_MULTISHOT, 1), (ENCH_QUICK_CHARGE, 3), (ENCH_UNBREAKING, 3)],
                display_name="§6Deepslate Volley",
            ),
            make_item(1, "minecraft:arrow", 64),
            make_item(2, "minecraft:emerald", 28),
            make_item(3, "minecraft:diamond_helmet", 1, ench=[(ENCH_PROTECTION, 3)]),
            make_item(4, "minecraft:spyglass", 1),
            make_item(5, "minecraft:compass", 1),
            make_item(6, "minecraft:clock", 1),
            make_item(7, "minecraft:golden_apple", 4),
            make_item(8, "minecraft:experience_bottle", 12),
            make_item(9, "minecraft:paper", 16),
        ],
        "evoker_library": [
            make_item(0, "minecraft:totem_of_undying", 1),
            make_item(1, "minecraft:enchanted_book", 1, ench=[(ENCH_MENDING, 1)]),
            make_item(2, "minecraft:enchanted_book", 1, ench=[(ENCH_LOOTING, 3)]),
            make_item(3, "minecraft:enchanted_book", 1, ench=[(ENCH_EFFICIENCY, 4)]),
            make_item(4, "minecraft:experience_bottle", 20),
            make_item(5, "minecraft:lapis_lazuli", 32),
            make_item(6, "minecraft:ender_pearl", 6),
            make_item(7, "minecraft:amethyst_shard", 16),
            make_item(8, "minecraft:glowstone_dust", 20),
            make_item(9, "minecraft:blaze_powder", 8),
            make_item(10, "minecraft:crying_obsidian", 6),
            make_item(11, "minecraft:golden_apple", 2),
        ],
        "belfry_captain": [
            make_item(
                0, "minecraft:crossbow", 1,
                ench=[(ENCH_PIERCING, 4), (ENCH_QUICK_CHARGE, 3), (ENCH_UNBREAKING, 3)],
                display_name="§6Watchtower Sentinel",
            ),
            make_item(1, "minecraft:diamond", 6),
            make_item(2, "minecraft:emerald", 24),
            make_item(3, "minecraft:totem_of_undying", 1),
            make_item(4, "minecraft:golden_apple", 3),
            make_item(5, "minecraft:spyglass", 1),
            make_item(6, "minecraft:arrow", 64),
            make_item(7, "minecraft:experience_bottle", 16),
            make_item(8, "minecraft:ender_pearl", 4),
            make_item(9, "minecraft:iron_block", 2),
        ],
        "forge_supply": [
            make_item(0, "minecraft:iron_ingot", 24),
            make_item(1, "minecraft:coal", 32),
            make_item(2, "minecraft:crossbow", 1),
            make_item(3, "minecraft:arrow", 48),
            make_item(4, "minecraft:shield", 1),
            make_item(5, "minecraft:iron_sword", 1),
            make_item(6, "minecraft:flint", 16),
            make_item(7, "minecraft:feather", 16),
            make_item(8, "minecraft:stick", 24),
            make_item(9, "minecraft:deepslate_bricks", 24),
        ],
        "prisoner_stash": [
            make_item(0, "minecraft:iron_pickaxe", 1, ench=[(ENCH_EFFICIENCY, 2), (ENCH_UNBREAKING, 2)]),
            make_item(1, "minecraft:bread", 12),
            make_item(2, "minecraft:golden_apple", 1),
            make_item(3, "minecraft:emerald", 8),
            make_item(4, "minecraft:iron_nugget", 24),
            make_item(5, "minecraft:chainmail_chestplate", 1),
            make_item(6, "minecraft:compass", 1),
            make_item(7, "minecraft:bone", 6),
        ],
        "gatehouse_guard": [
            make_item(0, "minecraft:crossbow", 1),
            make_item(1, "minecraft:arrow", 40),
            make_item(2, "minecraft:shield", 1),
            make_item(3, "minecraft:cooked_beef", 14),
            make_item(4, "minecraft:torch", 24),
            make_item(5, "minecraft:emerald", 10),
            make_item(6, "minecraft:iron_ingot", 8),
        ],
        "tower_nw": [
            make_item(0, "minecraft:crossbow", 1, ench=[(ENCH_QUICK_CHARGE, 1)]),
            make_item(1, "minecraft:arrow", 48),
            make_item(2, "minecraft:shield", 1),
            make_item(3, "minecraft:emerald", 12),
            make_item(4, "minecraft:iron_ingot", 10),
            make_item(5, "minecraft:bread", 16),
        ],
        "tower_ne": [
            make_item(0, "minecraft:crossbow", 1),
            make_item(1, "minecraft:arrow", 48),
            make_item(2, "minecraft:coal", 16),
            make_item(3, "minecraft:torch", 20),
            make_item(4, "minecraft:cooked_beef", 16),
            make_item(5, "minecraft:spyglass", 1),
            make_item(6, "minecraft:emerald", 8),
        ],
        "tower_sw": [
            make_item(0, "minecraft:crossbow", 1),
            make_item(1, "minecraft:arrow", 64),
            make_item(2, "minecraft:iron_boots", 1, ench=[(ENCH_UNBREAKING, 2)]),
            make_item(3, "minecraft:emerald", 10),
            make_item(4, "minecraft:bread", 12),
            make_item(5, "minecraft:iron_ingot", 6),
        ],
        "tower_se": [
            make_item(0, "minecraft:crossbow", 1, ench=[(ENCH_PIERCING, 3), (ENCH_QUICK_CHARGE, 2)]),
            make_item(1, "minecraft:arrow", 64),
            make_item(2, "minecraft:iron_sword", 1, ench=[(ENCH_UNBREAKING, 2)]),
            make_item(3, "minecraft:iron_chestplate", 1),
            make_item(4, "minecraft:golden_carrot", 10),
            make_item(5, "minecraft:emerald", 16),
        ],
    }


# ---------------------------------------------------------------------------
# Citadel Construction
# ---------------------------------------------------------------------------


def build_foundation_and_vault(b: StructureBuilder, loot: Dict[str, List[TagCompound]]) -> None:
    # Solid deepslate foundation across footprint (x=1..31, z=1..31, y=0..4)
    b.fill_fn(1, 0, 1, 31, 3, 31, b.foundation_stone)
    # Courtyard surface at y=4
    def ground_fn(x: int, y: int, z: int) -> Tuple[str, Dict[str, Any]]:
        if 14 <= x <= 18 and 20 <= z <= 31:
            if x in (14, 18):
                return ("minecraft:polished_deepslate", {})
            return b.weathered_tiles(x, y, z)
        h = det_hash(x, y, z, 51) % 100
        if h < 52:
            return ("minecraft:cobbled_deepslate", {})
        if h < 80:
            return ("minecraft:deepslate_bricks", {})
        if h < 92:
            return ("minecraft:cracked_deepslate_bricks", {})
        return ("minecraft:tuff", {})

    b.fill_fn(1, 4, 1, 31, 4, 31, ground_fn)

    # Entry apron outside south gate (z=32)
    b.fill(14, 4, 32, 18, 4, 32, "minecraft:polished_deepslate")
    b.fill(15, 4, 32, 17, 4, 32, "minecraft:deepslate_tiles")

    # Underground Secret Treasure Vault (shell x=9..23, y=0..4, z=6..19; interior x=10..22, y=1..3, z=7..18)
    for x in range(9, 24):
        for z in range(6, 20):
            is_edge = x in (9, 23) or z in (6, 19)
            if is_edge:
                for y in range(1, 4):
                    if (x in (9, 23) and z in (6, 12, 19)) or (z in (6, 19) and x in (9, 16, 23)):
                        b.set(x, y, z, "minecraft:chiseled_deepslate")
                    elif (x + y + z) % 2 == 0:
                        b.set(x, y, z, "minecraft:obsidian")
                    else:
                        b.set(x, y, z, "minecraft:deepslate", {"pillar_axis": TagString("y")})

    # Vault floor inlay at y=0
    for x in range(10, 23):
        for z in range(7, 19):
            if (x == 16 and z >= 12) or (z == 15):
                b.set(x, 0, z, "minecraft:gilded_blackstone")
            elif (x + z) % 3 == 0:
                b.set(x, 0, z, "minecraft:chiseled_deepslate")
            else:
                b.set(x, 0, z, "minecraft:deepslate_bricks")

    # Hollow vault interior
    b.air(10, 1, 7, 22, 3, 18)

    # Reinforced vault ceiling under Great Hall (y=4)
    b.fill(10, 4, 7, 22, 4, 18, "minecraft:deepslate_tiles")

    # Security iron-bar divider at z=12 leaving central archway x=15..17
    for x in range(10, 23):
        if x in (14, 18):
            b.fill(x, 1, 12, x, 3, 12, "minecraft:chiseled_deepslate")
        elif x < 14 or x > 18:
            b.fill(x, 1, 12, x, 3, 12, "minecraft:iron_bars")
    b.set(15, 3, 12, "minecraft:deepslate_brick_stairs", {"weirdo_direction": TagInt(STAIR_WEST), "upside_down_bit": TagByte(1)})
    b.set(17, 3, 12, "minecraft:deepslate_brick_stairs", {"weirdo_direction": TagInt(STAIR_EAST), "upside_down_bit": TagByte(1)})

    # Secret access shaft behind the throne at (16, 1..4, 10)
    # Ladder anchor pillar at (16, 1..3, 9) flanked by obsidian
    b.fill(16, 1, 9, 16, 3, 9, "minecraft:deepslate", {"pillar_axis": TagString("y")})
    b.fill(15, 1, 9, 15, 3, 9, "minecraft:obsidian")
    b.fill(17, 1, 9, 17, 3, 9, "minecraft:obsidian")
    for y in range(1, 4):
        b.set_ladder(16, y, 10, FACE_SOUTH)
    b.set_trapdoor(16, 4, 10, direction=3, open_bit=0, upside_down=1)

    # Vault lighting
    for lx, lz in [(13, 10), (19, 10), (13, 16), (19, 16)]:
        b.set_lantern(lx, 3, lz, soul=True, hanging=1)
    for cx, cz in [(13, 14), (19, 14)]:
        b.set(cx, 1, cz, "minecraft:soul_campfire", {"direction": TagInt(DIR_SOUTH), "extinguished": TagByte(0)})

    # Physical treasure stacks (emerald, gold, iron blocks + TNT corner stash)
    b.set(12, 1, 7, "minecraft:emerald_block")
    b.set(12, 2, 7, "minecraft:emerald_block")
    b.set(11, 1, 8, "minecraft:gold_block")
    b.set(13, 1, 7, "minecraft:iron_block")

    b.set(20, 1, 7, "minecraft:gold_block")
    b.set(20, 2, 7, "minecraft:iron_block")
    b.set(21, 1, 8, "minecraft:emerald_block")
    b.set(19, 1, 7, "minecraft:emerald_block")

    b.set(10, 1, 18, "minecraft:tnt")
    b.set(10, 2, 18, "minecraft:tnt")
    b.set(11, 1, 18, "minecraft:tnt")

    b.set(21, 1, 18, "minecraft:gold_block")
    b.set(22, 1, 18, "minecraft:emerald_block")
    b.set(22, 2, 18, "minecraft:iron_block")

    # Vault chests & barrels (3 chests + 2 barrels)
    b.set_chest(11, 1, 7, FACE_SOUTH, loot["vault_sovereign"])
    b.set_chest(21, 1, 7, FACE_SOUTH, loot["vault_aegis"])
    b.set_chest(16, 1, 18, FACE_NORTH, loot["vault_reliquary"])
    b.set_barrel(10, 1, 17, FACE_UP, loot["vault_demolition"])
    b.set_barrel(22, 1, 17, FACE_UP, loot["vault_hoard"])


def build_curtain_wall(b: StructureBuilder) -> None:
    def is_wall_ring(x: int, z: int) -> bool:
        return (
            1 <= x <= 31
            and 1 <= z <= 31
            and (x in (1, 2, 30, 31) or z in (1, 2, 30, 31))
        )

    def is_outer_edge(x: int, z: int) -> bool:
        return x in (1, 31) or z in (1, 31)

    for x in range(1, 32):
        for z in range(1, 32):
            if not is_wall_ring(x, z):
                continue
            # Footing y=5
            b.set(x, 5, z, "minecraft:cobbled_deepslate")
            # Core wall y=6..8
            for y in range(6, 9):
                b.set(x, y, z, *b.weathered_bricks(x, y, z))
            # Parapet level y=9
            if is_outer_edge(x, z):
                b.set(x, 9, z, "minecraft:polished_deepslate")
                # Mirror-symmetric battlements y=10..11 around center 16
                coord = x if z in (1, 31) else z
                dist = abs(coord - 16)
                if dist % 2 == 0:
                    b.set(x, 10, z, *b.weathered_bricks(x, 10, z))
                    if dist in (4, 8):
                        b.set_lantern(x, 11, z, soul=False, hanging=0)
                    else:
                        b.set_slab(x, 11, z, "minecraft:deepslate_brick_slab", top_slot=0)
                else:
                    b.set_wall(x, 10, z, "minecraft:deepslate_brick_wall")
            else:
                # Inner wall-walk plank deck at y=9
                b.set_planks(x, 9, z)

    # Carve arrow slits on outer curtain walls between towers & gatehouse
    slit_coords = [9, 13, 19, 23]
    for c in slit_coords:
        # North wall (z=1..2)
        b.set(c, 7, 1, "minecraft:air")
        b.set(c, 7, 2, "minecraft:air")
        b.set(c, 7, 1, "minecraft:iron_bars")
        # West wall (x=1..2)
        b.set(1, 7, c, "minecraft:air")
        b.set(2, 7, c, "minecraft:air")
        b.set(1, 7, c, "minecraft:iron_bars")
        # East wall (x=30..31)
        b.set(31, 7, c, "minecraft:air")
        b.set(30, 7, c, "minecraft:air")
        b.set(31, 7, c, "minecraft:iron_bars")
    for c in (9, 23):
        # South wall away from gatehouse (z=30..31)
        b.set(c, 7, 31, "minecraft:air")
        b.set(c, 7, 30, "minecraft:air")
        b.set(c, 7, 31, "minecraft:iron_bars")


def build_watchtowers(b: StructureBuilder, loot: Dict[str, List[TagCompound]]) -> None:
    towers = [
        # name, x0, z0, door_side, ladder_pos(x,z,facing), container_pos(x,z,facing,type,loot_key), banners
        (
            "NW", 1, 1, "south", (5, 5, FACE_WEST),
            (3, 2, FACE_SOUTH, "chest", "tower_nw"),
            [(3, 12, 0, FACE_NORTH), (0, 12, 3, FACE_WEST)],
        ),
        (
            "NE", 26, 1, "south", (27, 5, FACE_EAST),
            (29, 2, FACE_SOUTH, "barrel", "tower_ne"),
            [(28, 12, 0, FACE_NORTH), (32, 12, 3, FACE_EAST)],
        ),
        (
            "SW", 1, 26, "north", (5, 27, FACE_WEST),
            (3, 30, FACE_NORTH, "barrel", "tower_sw"),
            [(3, 12, 32, FACE_SOUTH), (0, 12, 28, FACE_WEST)],
        ),
        (
            "SE", 26, 26, "north", (27, 27, FACE_EAST),
            (29, 30, FACE_NORTH, "chest", "tower_se"),
            [(28, 12, 32, FACE_SOUTH), (32, 12, 28, FACE_EAST)],
        ),
    ]

    for _, x0, z0, door_side, (lx, lz, lface), (cx, cz, cface, ctype, lkey), banners in towers:
        x1, z1 = x0 + 5, z0 + 5

        # Clear interior volume
        b.air(x0 + 1, 5, z0 + 1, x1 - 1, 16, z1 - 1)
        # Floor tiles at y=4
        b.fill_fn(x0 + 1, 4, z0 + 1, x1 - 1, 4, z1 - 1, b.weathered_tiles)

        # Perimeter walls y=5..15
        for x in range(x0, x1 + 1):
            for z in range(z0, z1 + 1):
                is_border = x in (x0, x1) or z in (z0, z1)
                is_corner = x in (x0, x1) and z in (z0, z1)
                if not is_border:
                    continue
                for y in range(5, 16):
                    if is_corner:
                        b.set_log(x, y, z, "y")
                    elif y == 5:
                        b.set(x, y, z, "minecraft:cobbled_deepslate")
                    elif y in (9, 13):
                        b.set(x, y, z, "minecraft:polished_deepslate")
                    elif y in (14, 15):
                        # Open lookout arches on upper deck
                        is_mid = (x0 + 2 <= x <= x0 + 3) or (z0 + 2 <= z <= z0 + 3)
                        if is_mid and y == 14:
                            b.set_wall(x, y, z, "minecraft:deepslate_brick_wall")
                        elif is_mid and y == 15:
                            b.set(x, y, z, "minecraft:air")
                        else:
                            b.set(x, y, z, *b.weathered_bricks(x, y, z))
                    else:
                        b.set(x, y, z, *b.weathered_bricks(x, y, z))

        # Interior plank floors at y=9 and y=13
        for fy in (9, 13):
            for x in range(x0 + 1, x1):
                for z in range(z0 + 1, z1):
                    b.set_planks(x, fy, z)

        # Ground floor iron/dark_oak courtyard door
        if door_side == "south":
            b.set_door(x0 + 2, 5, z1, "minecraft:dark_oak_door", DIR_NORTH, hinge=0)
            b.set_door(x0 + 3, 5, z1, "minecraft:dark_oak_door", DIR_NORTH, hinge=1)
        else:
            b.set_door(x0 + 2, 5, z0, "minecraft:dark_oak_door", DIR_SOUTH, hinge=0)
            b.set_door(x0 + 3, 5, z0, "minecraft:dark_oak_door", DIR_SOUTH, hinge=1)

        # Parapet wall-walk openings connecting seamlessly at y=9 floor, y=10..11 air
        # NW: (6,10..11,2) & (2,10..11,6); NE: (26,10..11,2) & (30,10..11,6)
        # SW: (6,10..11,30) & (2,10..11,26); SE: (26,10..11,30) & (30,10..11,26)
        if x0 == 1 and z0 == 1:
            b.air(6, 10, 2, 6, 11, 2)
            b.air(2, 10, 6, 2, 11, 6)
            b.set_planks(6, 9, 2)
            b.set_planks(2, 9, 6)
        elif x0 == 26 and z0 == 1:
            b.air(26, 10, 2, 26, 11, 2)
            b.air(30, 10, 6, 30, 11, 6)
            b.set_planks(26, 9, 2)
            b.set_planks(30, 9, 6)
        elif x0 == 1 and z0 == 26:
            b.air(6, 10, 30, 6, 11, 30)
            b.air(2, 10, 26, 2, 11, 26)
            b.set_planks(6, 9, 30)
            b.set_planks(2, 9, 26)
        else:
            b.air(26, 10, 30, 26, 11, 30)
            b.air(30, 10, 26, 30, 11, 26)
            b.set_planks(26, 9, 30)
            b.set_planks(30, 9, 26)

        # Iron-bar window slits on outer faces (y=6..7 and y=11..12)
        for wy in (6, 7, 11, 12):
            if z0 == 1:
                b.set(x0 + 2, wy, z0, "minecraft:iron_bars")
                b.set(x0 + 3, wy, z0, "minecraft:iron_bars")
            else:
                b.set(x0 + 2, wy, z1, "minecraft:iron_bars")
                b.set(x0 + 3, wy, z1, "minecraft:iron_bars")
            if x0 == 1:
                b.set(x0, wy, z0 + 2, "minecraft:iron_bars")
                b.set(x0, wy, z0 + 3, "minecraft:iron_bars")
            else:
                b.set(x1, wy, z0 + 2, "minecraft:iron_bars")
                b.set(x1, wy, z0 + 3, "minecraft:iron_bars")

        # Continuous internal ladder y=5..13 (piercing floor hatches cleanly)
        for ly in range(5, 14):
            b.set_ladder(lx, ly, lz, lface)

        # Interior ceiling roof slab at y=16 + overhanging deepslate tile eaves & crenellations
        b.fill_fn(x0 - 1, 16, z0 - 1, x1 + 1, 16, z1 + 1, b.weathered_tiles)
        for x in range(x0 - 1, x1 + 2):
            for z in range(z0 - 1, z1 + 2):
                is_outer = x in (x0 - 1, x1 + 1) or z in (z0 - 1, z1 + 1)
                if is_outer:
                    if x in (x0 - 1, x1 + 1) and z in (z0 - 1, z1 + 1):
                        b.set(x, 16, z, "minecraft:polished_deepslate")
                        b.set_slab(x, 17, z, "minecraft:deepslate_tile_slab", top_slot=0)
                    elif (x + z) % 2 == 0:
                        b.set(x, 17, z, "minecraft:deepslate_bricks")
                    else:
                        b.set_wall(x, 17, z, "minecraft:deepslate_brick_wall")
        # Hanging lantern on upper lookout ceiling & ground floor lantern
        b.set_lantern(x0 + 3, 15, z0 + 3, soul=False, hanging=1)
        b.set_lantern(x0 + 3, 8, z0 + 3, soul=False, hanging=1)

        # Tower loot container on 2nd floor (y=10)
        if ctype == "chest":
            b.set_chest(cx, 10, cz, cface, loot[lkey])
        else:
            b.set_barrel(cx, 10, cz, cface, loot[lkey])

        # Outer ominous banners
        for bx, by, bz, bface in banners:
            b.set_wall_banner(bx, by, bz, bface)


def build_gatehouse(b: StructureBuilder, loot: Dict[str, List[TagCompound]]) -> None:
    # Gatehouse occupies x=12..20, z=28..31 (with outer braziers/banners at z=32)
    b.air(12, 5, 28, 20, 15, 31)

    # Solid side bastions x=12..13 and x=19..20, z=28..31, y=5..12
    for x in (12, 13, 19, 20):
        for z in range(28, 32):
            for y in range(5, 13):
                if x in (12, 20) and z in (28, 31):
                    b.set(x, y, z, "minecraft:chiseled_deepslate" if y in (5, 9, 12) else "minecraft:deepslate", {"pillar_axis": TagString("y")} if y not in (5, 9, 12) else {})
                else:
                    b.set(x, y, z, *b.weathered_bricks(x, y, z))

    # Central bridge deck above gate archway (x=14..18, z=28..31, y=9)
    b.fill(14, 9, 28, 18, 9, 31, "minecraft:deepslate_bricks")
    b.fill_fn(14, 9, 29, 18, 9, 30, b.weathered_tiles)

    # Railings along central bridge parapet
    for x in range(14, 19):
        b.set_wall(x, 10, 28, "minecraft:deepslate_brick_wall")
        if x in (14, 16, 18):
            b.set(x, 10, 31, "minecraft:deepslate_bricks")
            b.set_slab(x, 11, 31, "minecraft:deepslate_brick_slab", top_slot=0)
        else:
            b.set_wall(x, 10, 31, "minecraft:deepslate_brick_wall")

    # Side bastion battlements (y=13..14) + inner doorway flush at y=9 -> deck access!
    for x in (12, 13, 19, 20):
        for z in range(28, 32):
            if (x in (12, 20) or z in (28, 31)) and (x + z) % 2 == 0:
                b.set(x, 13, z, "minecraft:deepslate_bricks")
                b.set_slab(x, 14, z, "minecraft:deepslate_brick_slab", top_slot=0)
            elif x in (12, 20) or z in (28, 31):
                b.set_wall(x, 13, z, "minecraft:deepslate_brick_wall")

    # Clear walkway connecting curtain wall (y=9 floor, y=10..11 air) through side bastions
    b.set_planks(12, 9, 30)
    b.set_planks(13, 9, 30)
    b.set_planks(19, 9, 30)
    b.set_planks(20, 9, 30)
    b.air(12, 10, 29, 13, 11, 30)
    b.air(19, 10, 29, 20, 11, 30)
    b.set_planks(12, 9, 29)
    b.set_planks(13, 9, 29)
    b.set_planks(19, 9, 29)
    b.set_planks(20, 9, 29)
    b.set_wall(12, 10, 28, "minecraft:deepslate_brick_wall")
    b.set_wall(20, 10, 28, "minecraft:deepslate_brick_wall")

    # Gatehouse archway clearance (x=14..18, y=5..8, z=28..31)
    b.air(14, 5, 28, 18, 8, 31)
    # Gothic arch stairs & flanking chiseled pillars at z=31 and z=28
    for az in (28, 31):
        b.set_stair(14, 8, az, "minecraft:deepslate_brick_stairs", STAIR_WEST, upside_down=1)
        b.set_stair(18, 8, az, "minecraft:deepslate_brick_stairs", STAIR_EAST, upside_down=1)
    # Raised iron portcullis across x=15..17, y=8 at z=30 (open passage y=5..7 below!)
    for x in range(15, 18):
        b.set(x, 8, 30, "minecraft:iron_bars")
    # Decorative overhang keystone slab & lantern at gate front (z=32; bottom slab top_slot=0 has bottom face at y+0.0 flush with hanging lantern)
    b.set_slab(16, 9, 32, "minecraft:polished_deepslate_slab", top_slot=0)
    b.set_lantern(16, 8, 32, soul=False, hanging=1)

    # Outer twin campfire braziers on polished deepslate pedestals (x=12 & x=20, z=32)
    for bx in (12, 20):
        b.set(bx, 4, 32, "minecraft:polished_deepslate")
        b.set(bx, 5, 32, "minecraft:campfire", {"direction": TagInt(DIR_SOUTH), "extinguished": TagByte(0)})

    # Twin Ominous Wall Banners flanking the arch (attached to z=31 bastions)
    b.set_wall_banner(13, 8, 32, FACE_SOUTH)
    b.set_wall_banner(19, 8, 32, FACE_SOUTH)

    # Guard barrels inside gatehouse deck
    b.set_barrel(13, 10, 29, FACE_SOUTH, loot["gatehouse_guard"])

    # Warm lanterns inside bastion passages
    b.set_lantern(12, 11, 30, soul=False, hanging=1)
    b.set_lantern(20, 11, 30, soul=False, hanging=1)


def build_courtyard(b: StructureBuilder, loot: Dict[str, List[TagCompound]]) -> None:
    # Road lamp posts
    for lx in (13, 19):
        b.set_wall(lx, 5, 23, "minecraft:deepslate_brick_wall")
        b.set_wall(lx, 6, 23, "minecraft:deepslate_brick_wall")
        b.set_lantern(lx, 7, 23, soul=False, hanging=0)

    # West Prisoner Cage (x=7..11, z=21..25)
    for x in range(7, 12):
        for z in range(21, 26):
            if (x + z) % 2 == 0:
                b.set(x, 4, z, "minecraft:mossy_cobblestone")
            else:
                b.set(x, 4, z, "minecraft:cobbled_deepslate")
    b.air(7, 5, 21, 11, 8, 25)
    for x in range(7, 12):
        for z in range(21, 26):
            is_corner = x in (7, 11) and z in (21, 25)
            is_border = x in (7, 11) or z in (21, 25)
            if is_corner:
                for y in range(5, 9):
                    b.set_log(x, y, z, "y")
            elif is_border:
                for y in range(5, 8):
                    b.set(x, y, z, "minecraft:iron_bars")
            # Roof at y=8
            if is_border:
                b.set_slab(x, 8, z, "minecraft:deepslate_brick_slab", top_slot=0)
            else:
                b.set_planks(x, 8, z)
    # Cage iron door on east wall facing courtyard road
    b.set_door(11, 5, 23, "minecraft:iron_door", DIR_WEST, hinge=0)
    # Hanging chain & soul lantern inside cage
    b.set(9, 7, 23, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set_lantern(9, 6, 23, soul=True, hanging=1)
    b.set(8, 7, 22, "minecraft:web")
    b.set(10, 7, 24, "minecraft:web")
    b.set_barrel(8, 5, 24, FACE_EAST, loot["prisoner_stash"])

    # East Archery Range & Field Forge (x=21..25, z=21..25)
    # Targets on hay bales along x=25
    b.set(25, 5, 22, "minecraft:hay_block", {"deprecated": TagInt(0), "pillar_axis": TagString("y")})
    b.set(25, 6, 22, "minecraft:target")
    b.set(25, 5, 23, "minecraft:hay_block", {"deprecated": TagInt(0), "pillar_axis": TagString("y")})
    b.set(25, 5, 24, "minecraft:hay_block", {"deprecated": TagInt(0), "pillar_axis": TagString("y")})
    b.set(25, 6, 24, "minecraft:target")

    # Forge stations along z=21
    b.set(21, 5, 21, "minecraft:blast_furnace", {"facing_direction": TagInt(FACE_SOUTH)})
    b.set(22, 5, 21, "minecraft:anvil", {"damage": TagString("undamaged"), "direction": TagInt(DIR_EAST)})
    b.set(23, 5, 21, "minecraft:cauldron", {"cauldron_liquid": TagString("water"), "fill_level": TagInt(6)})
    b.set(24, 5, 21, "minecraft:grindstone", {"attachment": TagString("standing"), "direction": TagInt(DIR_SOUTH)})
    b.set(21, 5, 24, "minecraft:fletching_table")

    # Small forge canopy over z=20..21 (x=21..24; bottom slabs top_slot=0 have bottom face flush with the hanging lantern below)
    for fx in (21, 24):
        for fy in range(5, 8):
            b.set(fx, fy, 20, "minecraft:fence", {"wood_type": TagString("dark_oak")})
    for fx in range(21, 25):
        b.set_slab(fx, 8, 20, "minecraft:deepslate_brick_slab", top_slot=0)
        b.set_slab(fx, 8, 21, "minecraft:deepslate_brick_slab", top_slot=0)
    b.set_lantern(22, 7, 21, soul=False, hanging=1)

    # Armory Supply Chest
    b.set_chest(22, 5, 25, FACE_NORTH, loot["forge_supply"])


def build_keep(b: StructureBuilder, loot: Dict[str, List[TagCompound]]) -> None:
    # Keep footprint: x=9..23, z=6..19; ground floor y=5..9, 2nd floor deck y=10,
    # war room y=11..15, belfry deck y=16, pitched spire roof y=17..25, beacons y=26.
    b.air(10, 5, 7, 22, 24, 18)

    # Keep exterior walls y=5..17
    for x in range(9, 24):
        for z in range(6, 20):
            is_border = x in (9, 23) or z in (6, 19)
            if not is_border:
                continue
            is_corner = x in (9, 23) and z in (6, 19)
            for y in range(5, 18):
                if is_corner:
                    b.set_log(x, y, z, "y")
                elif y == 5:
                    b.set(x, y, z, "minecraft:cobbled_deepslate")
                elif y in (10, 16):
                    b.set(x, y, z, "minecraft:polished_deepslate")
                else:
                    b.set(x, y, z, *b.weathered_bricks(x, y, z))

    # Ground-floor interior pilasters / buttresses (exterior x=8, 24; z=5)
    for z in (6, 12, 19):
        b.set(8, 5, z, "minecraft:chiseled_deepslate")
        b.set(8, 6, z, "minecraft:deepslate_bricks")
        b.set_stair(8, 7, z, "minecraft:deepslate_brick_stairs", STAIR_EAST, upside_down=0)
        b.set(24, 5, z, "minecraft:chiseled_deepslate")
        b.set(24, 6, z, "minecraft:deepslate_bricks")
        b.set_stair(24, 7, z, "minecraft:deepslate_brick_stairs", STAIR_WEST, upside_down=0)
    for x in (9, 16, 23):
        b.set(x, 5, 5, "minecraft:chiseled_deepslate")
        b.set(x, 6, 5, "minecraft:deepslate_bricks")
        b.set_stair(x, 7, 5, "minecraft:deepslate_brick_stairs", STAIR_SOUTH, upside_down=0)

    # Second floor deck at y=10 (dark oak planks bordered with polished deepslate)
    for x in range(10, 23):
        for z in range(7, 19):
            if x in (10, 22) or z in (7, 18):
                b.set(x, 10, z, "minecraft:polished_deepslate")
            else:
                b.set_planks(x, 10, z)

    # Belfry deck at y=16
    for x in range(10, 23):
        for z in range(7, 19):
            b.set_planks(x, 16, z)

    # ---------------- GROUND FLOOR: GREAT HALL (y=5..9) ----------------
    # Double dark oak door entrance centered at x=15..16, z=19
    b.set_door(15, 5, 19, "minecraft:dark_oak_door", DIR_NORTH, hinge=0)
    b.set_door(16, 5, 19, "minecraft:dark_oak_door", DIR_NORTH, hinge=1)
    # Grand door framing & portico overhang
    for dy in range(5, 9):
        b.set(14, dy, 19, "minecraft:chiseled_deepslate")
        b.set(17, dy, 19, "minecraft:chiseled_deepslate")
    b.set(15, 7, 19, "minecraft:chiseled_deepslate")
    b.set(16, 7, 19, "minecraft:chiseled_deepslate")
    b.set(15, 8, 19, "minecraft:gilded_blackstone")
    b.set(16, 8, 19, "minecraft:gilded_blackstone")
    # Portico awning at z=20 (bottom slabs top_slot=0 have bottom face flush with hanging lanterns below)
    for px in range(14, 18):
        b.set_slab(px, 8, 20, "minecraft:deepslate_tile_slab", top_slot=0)
    b.set_lantern(14, 7, 20, soul=False, hanging=1)
    b.set_lantern(17, 7, 20, soul=False, hanging=1)
    # Ominous wall banners flanking Keep entrance
    b.set_wall_banner(13, 7, 20, FACE_SOUTH)
    b.set_wall_banner(18, 7, 20, FACE_SOUTH)

    # Ground floor tall iron_bars windows
    for wx in (11, 12, 20, 21):
        b.fill(wx, 6, 19, wx, 7, 19, "minecraft:iron_bars")
        b.fill(wx, 6, 6, wx, 7, 6, "minecraft:iron_bars")
    for wz in (9, 10, 14, 15):
        b.fill(23, 6, wz, 23, 7, wz, "minecraft:iron_bars")
        if wz in (9, 10):
            b.fill(9, 6, wz, 9, 7, wz, "minecraft:iron_bars")

    # Red carpet runner aligned to throne at x=16
    for z in range(12, 19):
        for cx in (15, 16, 17):
            b.set(cx, 5, z, "minecraft:carpet", {"color": TagString("red")})

    # Throne backdrop wall at z=8 (leaving z=9..10 walkway open to access trapdoor behind throne!)
    for bx in range(14, 19):
        for by in range(5, 9):
            if bx == 16 and by in (6, 7):
                b.set(bx, by, 8, "minecraft:gilded_blackstone")
            elif bx in (14, 18) or by == 8:
                b.set(bx, by, 8, "minecraft:chiseled_deepslate")
            else:
                b.set(bx, by, 8, "minecraft:deepslate_bricks")
    # Overhead banner on backdrop wall (high enough to walk underneath at z=9)
    b.set_wall_banner(16, 7, 9, FACE_SOUTH)
    # Ensure secret vault trapdoor at (16, 4, 10) is clear directly above!
    b.air(15, 5, 10, 17, 7, 10)

    # Warlord Throne chair at (16, 5, 11) facing South (backrest on North side = STAIR_NORTH)
    b.set_stair(16, 5, 11, "minecraft:dark_oak_stairs", STAIR_NORTH, upside_down=0)
    b.set_stair(15, 5, 11, "minecraft:deepslate_brick_stairs", STAIR_WEST, upside_down=0)
    b.set_stair(17, 5, 11, "minecraft:deepslate_brick_stairs", STAIR_EAST, upside_down=0)
    b.set_standing_banner(14, 5, 11, 0)  # facing south
    b.set_standing_banner(18, 5, 11, 0)  # facing south

    # Central Great Hall chandelier
    b.set(16, 9, 15, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set(16, 8, 15, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set_lantern(16, 7, 15, soul=False, hanging=1)
    # Flanking floor lanterns
    b.set_lantern(13, 5, 10, soul=True, hanging=0)
    b.set_lantern(19, 5, 10, soul=True, hanging=0)

    # Workstations along east wall
    b.set(22, 5, 16, "minecraft:smithing_table")
    b.set(22, 5, 17, "minecraft:crafting_table")
    b.set(22, 5, 18, "minecraft:fletching_table")
    b.set(21, 5, 18, "minecraft:grindstone", {"attachment": TagString("standing"), "direction": TagInt(DIR_NORTH)})

    # Pillager Mob Spawner recessed in iron-bar framed alcove at (21, 7, 14)
    b.set(21, 5, 14, "minecraft:chiseled_deepslate")
    b.set(21, 6, 14, "minecraft:chiseled_deepslate")
    b.set_spawner(21, 7, 14, "minecraft:pillager")
    b.set(21, 8, 14, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set(21, 9, 14, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set(20, 8, 13, "minecraft:iron_bars")
    b.set(20, 8, 15, "minecraft:iron_bars")
    b.set(22, 8, 13, "minecraft:iron_bars")
    b.set(22, 8, 15, "minecraft:iron_bars")

    # 2 Great Hall Armory Chests
    b.set_chest(12, 5, 18, FACE_NORTH, loot["hall_pillager"])
    b.set_chest(19, 5, 18, FACE_NORTH, loot["hall_vindicator"])

    # West Interior Staircase (x=10..11, z=17 down-to z=12, rising y=5 to y=10 -> lands on y=11 deck at z=11)
    for step_idx in range(6):
        sy = 5 + step_idx
        sz = 17 - step_idx
        for sx in (10, 11):
            # Support column under stair
            for uy in range(5, sy):
                b.set(sx, uy, sz, "minecraft:deepslate_bricks")
            b.set_stair(sx, sy, sz, "minecraft:deepslate_brick_stairs", STAIR_NORTH, upside_down=0)
            # Clear headroom above stairs including cutting through y=10 deck
            for cy in range(sy + 1, max(11, sy + 4)):
                if cy <= 15:
                    b.set(sx, cy, sz, "minecraft:air")
    # Stairwell safety railing on second floor (x=12, y=11, z=12..16)
    for gz in range(12, 17):
        b.set_wall(12, 11, gz, "minecraft:deepslate_brick_wall")

    # ---------------- SECOND FLOOR: WAR ROOM & EVOKER LIBRARY (y=11..15) ----------------
    # Tall arched windows
    for wx in (13, 14, 15, 17, 18, 19):
        b.fill(wx, 12, 19, wx, 14, 19, "minecraft:iron_bars")
        if wx in (14, 15, 17, 18):
            b.fill(wx, 12, 6, wx, 14, 6, "minecraft:iron_bars")
    for wz in (10, 11, 14, 15):
        b.fill(9, 12, wz, 9, 14, wz, "minecraft:iron_bars")
        b.fill(23, 12, wz, 23, 14, wz, "minecraft:iron_bars")

    # Central War Map Table (x=15..17, z=13..15)
    for tx in range(15, 18):
        for tz in range(13, 16):
            if tx == 16 and tz == 14:
                b.set(tx, 11, tz, "minecraft:cartography_table")
            elif (tx + tz) % 3 == 0:
                b.set(tx, 11, tz, "minecraft:wool", {"color": TagString("red")})
            elif (tx + tz) % 2 == 0:
                b.set(tx, 11, tz, "minecraft:wool", {"color": TagString("gray")})
            else:
                b.set(tx, 11, tz, "minecraft:wool", {"color": TagString("black")})
    b.set_lantern(15, 12, 13, soul=False, hanging=0)
    b.set_lantern(17, 12, 15, soul=False, hanging=0)
    # Seats around map table
    b.set_stair(14, 11, 14, "minecraft:dark_oak_stairs", STAIR_WEST, upside_down=0)
    b.set_stair(18, 11, 14, "minecraft:dark_oak_stairs", STAIR_EAST, upside_down=0)
    b.set_stair(16, 11, 12, "minecraft:dark_oak_stairs", STAIR_NORTH, upside_down=0)
    b.set_stair(16, 11, 16, "minecraft:dark_oak_stairs", STAIR_SOUTH, upside_down=0)

    # Evoker Arcane Library Nook (x=17..22, z=7..12)
    b.fill(18, 10, 8, 20, 10, 10, "minecraft:crying_obsidian")
    b.set(19, 11, 9, "minecraft:enchanting_table")
    for bx in (17, 18, 19, 20):
        b.set(bx, 11, 7, "minecraft:bookshelf")
        b.set(bx, 12, 7, "minecraft:bookshelf")
    for bz in (10, 11):
        b.set(22, 11, bz, "minecraft:bookshelf")
        b.set(22, 12, bz, "minecraft:bookshelf")
    b.set(22, 11, 12, "minecraft:brewing_stand", {
        "brewing_stand_slot_a_bit": TagByte(0),
        "brewing_stand_slot_b_bit": TagByte(0),
        "brewing_stand_slot_c_bit": TagByte(0),
    })
    b.set(19, 15, 9, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set_lantern(19, 14, 9, soul=True, hanging=1)
    b.set(16, 15, 14, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set_lantern(16, 14, 14, soul=False, hanging=1)
    b.set(10, 15, 7, "minecraft:web")
    b.set(22, 15, 18, "minecraft:web")

    # Vindicator Mob Spawner in NW cage (11, 13, 8)
    b.set(11, 11, 8, "minecraft:crying_obsidian")
    b.set(11, 12, 8, "minecraft:crying_obsidian")
    b.set_spawner(11, 13, 8, "minecraft:vindicator")
    b.set(11, 14, 8, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set(11, 15, 8, "minecraft:chain", {"pillar_axis": TagString("y")})
    b.set(10, 13, 9, "minecraft:iron_bars")
    b.set(10, 14, 9, "minecraft:iron_bars")

    # 2 War Room / Evoker Chests
    b.set_chest(13, 11, 7, FACE_SOUTH, loot["war_room_commander"])
    b.set_chest(22, 11, 14, FACE_WEST, loot["evoker_library"])

    # Belfry Ladder at (21, 11..16, 7) mounted on keep north wall z=6
    for ly in range(11, 17):
        b.set_ladder(21, ly, 7, FACE_SOUTH)

    # ---------------- BELFRY & PITCHED DEEPSLATE TILE SPIRE (y=17..26) ----------------
    # Lookout windows on North/South walls at y=17..20
    for z in (6, 19):
        for wx in range(14, 19):
            b.set_wall(wx, 17, z, "minecraft:deepslate_brick_wall")
            b.air(wx, 18, z, wx, 20, z)
    # Gable triangles on North/South walls (z=6, z=19) filling inside roof pitch
    for x in range(9, 24):
        dist = abs(x - 16)
        peak_y = 25 - dist
        for z in (6, 19):
            for y in range(18, peak_y):
                # Keep central lookout open at y=18..20 on x=14..18
                if 14 <= x <= 18 and 18 <= y <= 20:
                    continue
                if x == 16 and y in (22, 23):
                    b.set(x, y, z, "minecraft:crying_obsidian")
                elif x in (13, 19) and y == 19:
                    b.set(x, y, z, "minecraft:chiseled_deepslate")
                elif (x in (11, 12, 20, 21) and y == 18):
                    b.set(x, y, z, "minecraft:iron_bars")
                else:
                    b.set(x, y, z, *b.weathered_bricks(x, y, z))

    # East/West lookout slits at y=17 (right under roof eaves)
    for wz in range(11, 15):
        b.set_wall(9, 17, wz, "minecraft:deepslate_brick_wall")
        b.set_wall(23, 17, wz, "minecraft:deepslate_brick_wall")

    # Pitched Deepslate Tile Roof spanning x=8..24, z=5..20 (y=17 eaves -> y=25 ridge)
    for z in range(5, 21):
        is_trim = z in (5, 20)
        stair_name = "minecraft:deepslate_brick_stairs" if is_trim else "minecraft:deepslate_tile_stairs"
        for dist in range(1, 9):
            ry = 25 - dist
            # West slope (ascending toward East -> STAIR_EAST)
            wx = 16 - dist
            b.set_stair(wx, ry, z, stair_name, STAIR_EAST, upside_down=0)
            # East slope (ascending toward West -> STAIR_WEST)
            ex = 16 + dist
            b.set_stair(ex, ry, z, stair_name, STAIR_WEST, upside_down=0)
            # Upside-down corbel stairs under outer eaves at y=16 (z=6..19)
            if dist == 8 and 6 <= z <= 19:
                b.set_stair(wx, ry - 1, z, "minecraft:deepslate_brick_stairs", STAIR_EAST, upside_down=1)
                b.set_stair(ex, ry - 1, z, "minecraft:deepslate_brick_stairs", STAIR_WEST, upside_down=1)
        # Central ridge beam at x=16, y=25
        b.set(16, 25, z, "minecraft:polished_deepslate" if z in (5, 12, 20) else "minecraft:deepslate_bricks")

    # Glowing soul lantern spire beacons at y=26
    for bz in (5, 12, 20):
        b.set_lantern(16, 26, bz, soul=True, hanging=0)

    # Interior dark oak roof trusses every 3 blocks along Z
    for tz in (8, 11, 14, 17):
        for tx in range(13, 20):
            b.set_log(tx, 21, tz, "x")
        if tz in (8, 17):
            b.set_log(13, 17, tz, "y")
            b.set_log(13, 18, tz, "y")
            b.set_log(13, 19, tz, "y")
            b.set_log(13, 20, tz, "y")
            b.set_log(19, 17, tz, "y")
            b.set_log(19, 18, tz, "y")
            b.set_log(19, 19, tz, "y")
            b.set_log(19, 20, tz, "y")

    # Hanging Raid Alarm Bell in Belfry center (16, 21, 13) hanging from dark oak crossbeam at y=22
    for tx in range(14, 19):
        b.set_log(tx, 22, 13, "x")
    b.set(16, 21, 13, "minecraft:bell", {
        "attachment": TagString("hanging"),
        "direction": TagInt(DIR_SOUTH),
        "toggle_bit": TagByte(0),
    })

    # Captain's Stash Chest & flanking banners at Belfry
    b.set_chest(16, 17, 17, FACE_NORTH, loot["belfry_captain"])
    b.set_standing_banner(14, 17, 17, 0)
    b.set_standing_banner(18, 17, 17, 0)
    b.set_wall_banner(16, 21, 5, FACE_NORTH)
    b.set_wall_banner(16, 21, 20, FACE_SOUTH)

    # Belfry warm lanterns
    b.set_lantern(12, 17, 12, soul=False, hanging=0)
    b.set_lantern(20, 17, 12, soul=False, hanging=0)


# ---------------------------------------------------------------------------
# Validation & ASCII Slice Maps
# ---------------------------------------------------------------------------


MAX_STACK_1_ITEMS = {
    "minecraft:saddle",
    "minecraft:flint_and_steel",
    "minecraft:totem_of_undying",
    "minecraft:crossbow",
    "minecraft:bow",
    "minecraft:shield",
    "minecraft:enchanted_book",
    "minecraft:spyglass",
    "minecraft:diamond_horse_armor",
    "minecraft:iron_horse_armor",
    "minecraft:golden_horse_armor",
    "minecraft:leather_horse_armor",
    "minecraft:potion",
    "minecraft:splash_potion",
    "minecraft:lingering_potion",
    "minecraft:trident",
    "minecraft:elytra",
    "minecraft:shears",
    "minecraft:fishing_rod",
    "minecraft:water_bucket",
    "minecraft:lava_bucket",
    "minecraft:milk_bucket",
    "minecraft:powder_snow_bucket",
    "minecraft:cod_bucket",
    "minecraft:salmon_bucket",
    "minecraft:pufferfish_bucket",
    "minecraft:tropical_fish_bucket",
    "minecraft:axolotl_bucket",
    "minecraft:tadpole_bucket",
    "minecraft:writable_book",
}
MAX_STACK_1_SUFFIXES = (
    "_sword", "_pickaxe", "_axe", "_shovel", "_hoe",
    "_helmet", "_chestplate", "_leggings", "_boots",
)
MAX_STACK_16_ITEMS = {
    "minecraft:ender_pearl",
    "minecraft:snowball",
    "minecraft:egg",
    "minecraft:honey_bottle",
    "minecraft:banner",
    "minecraft:standing_banner",
    "minecraft:wall_banner",
    "minecraft:bucket",
    "minecraft:written_book",
}
MAX_STACK_16_SUFFIXES = ("_sign", "_hanging_sign")
SOLID_LANTERN_SUPPORT = {
    "minecraft:stone",
    "minecraft:tuff",
    "minecraft:deepslate",
    "minecraft:cobbled_deepslate",
    "minecraft:polished_deepslate",
    "minecraft:deepslate_bricks",
    "minecraft:cracked_deepslate_bricks",
    "minecraft:deepslate_tiles",
    "minecraft:cracked_deepslate_tiles",
    "minecraft:chiseled_deepslate",
    "minecraft:reinforced_deepslate",
    "minecraft:planks",
    "minecraft:log",
    "minecraft:log2",
    "minecraft:wool",
    "minecraft:obsidian",
    "minecraft:crying_obsidian",
    "minecraft:gilded_blackstone",
    "minecraft:hay_block",
    "minecraft:target",
    "minecraft:bookshelf",
    "minecraft:smithing_table",
    "minecraft:fletching_table",
    "minecraft:cartography_table",
    "minecraft:stone_bricks",
    "minecraft:blackstone",
    "minecraft:polished_blackstone",
    "minecraft:polished_blackstone_bricks",
}


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise RuntimeError(message)


def _is_stack_limit_1(item_name: str) -> bool:
    return item_name in MAX_STACK_1_ITEMS or item_name.endswith(MAX_STACK_1_SUFFIXES)


def _is_stack_limit_16(item_name: str) -> bool:
    return item_name in MAX_STACK_16_ITEMS or item_name.endswith(MAX_STACK_16_SUFFIXES)


def _has_valid_lantern_support(entry: TagCompound, hanging: bool) -> bool:
    name = entry["name"].value
    states = entry["states"]
    if name in SOLID_LANTERN_SUPPORT:
        return True
    if hanging and name == "minecraft:chain":
        return "pillar_axis" in states and states["pillar_axis"].value == "y"
    if not hanging and name.endswith("_wall"):
        return True
    if name.endswith("_slab") and "top_slot_bit" in states:
        slot_val = states["top_slot_bit"].value
        if slot_val not in (0, 1):
            return False
        is_top = slot_val == 1
        # A hanging lantern hangs from a BOTTOM slab (bottom face flush at y);
        # a standing lantern rests on a TOP slab (top face flush at y+1).
        return (not is_top) if hanging else is_top
    return False


def validate_roundtrip_bytes(raw: bytes, label: str = "<memory>") -> TagCompound:
    reader = NBTReader(raw)
    root_name, root, trailing = reader.read_root()
    _require(root_name == "", f"Expected empty root name, got {root_name!r}")
    _require(trailing == 0, f"Unexpected trailing bytes: {trailing}")
    _require(root["format_version"].value == 1, f"Bad format_version: {root['format_version'].value}")

    size = [t.value for t in root["size"].items]
    _require(size == [SIZE_X, SIZE_Y, SIZE_Z], f"Unexpected size: {size}")

    struct_tag = root["structure"]
    layers = struct_tag["block_indices"].items
    _require(len(layers) == 2, f"Expected 2 block_indices layers, got {len(layers)}")
    primary = [t.value for t in layers[0].items]
    secondary = [t.value for t in layers[1].items]
    _require(len(primary) == VOLUME and len(secondary) == VOLUME, "Layer length mismatch")

    palette = struct_tag["palette"]["default"]["block_palette"].items
    _require(len(palette) > 0, "Empty palette")
    for idx in primary:
        _require(0 <= idx < len(palette), f"Primary palette index out of bounds: {idx}")
    for idx in secondary:
        _require(idx == -1, f"Expected secondary layer -1, got {idx}")

    # Validate slab top_slot_bit on EVERY slab in the palette, not just lantern supports
    for entry in palette:
        _require("name" in entry and "states" in entry and "version" in entry, "Palette entry missing required keys")
        _require(entry["version"].value == PALETTE_VERSION, f"Unexpected palette version: {entry['version'].value}")
        bname = entry["name"].value
        _require(bname != "minecraft:cobweb", "Java ID minecraft:cobweb is invalid on Bedrock; use minecraft:web")
        if bname.endswith("_slab"):
            _require("top_slot_bit" in entry["states"], f"Slab {bname} missing required top_slot_bit state")
            top_slot = entry["states"]["top_slot_bit"]
            _require(isinstance(top_slot, TagByte) and top_slot.value in (0, 1),
                     f"Invalid top_slot_bit {top_slot!r} on {bname}")

    # Verify every block_position_data entry matches its block & coordinates
    bpd = struct_tag["palette"]["default"]["block_position_data"]
    expected_map = {
        "Chest": {"minecraft:chest"},
        "Barrel": {"minecraft:barrel"},
        "MobSpawner": {"minecraft:mob_spawner"},
        "Banner": {"minecraft:standing_banner", "minecraft:wall_banner"},
    }
    chest_count = barrel_count = spawner_count = banner_count = loot_stacks = 0
    spawner_entities: List[str] = []

    for k, wrapper in bpd.items():
        flat = int(k)
        _require(str(flat) == k and 0 <= flat < VOLUME, f"Invalid block_position_data key: {k}")
        x, y, z = unflatten_index(flat)
        bname = palette[primary[flat]]["name"].value
        be = wrapper["block_entity_data"]
        be_id = be["id"].value
        _require(bname in expected_map.get(be_id, set()), f"BE mismatch at {(x,y,z)}: {be_id} vs {bname}")
        _require((be["x"].value, be["y"].value, be["z"].value) == (x, y, z),
                 f"BE coords mismatch: key={(x,y,z)} vs tag={(be['x'].value, be['y'].value, be['z'].value)}")

        if be_id in ("Chest", "Barrel"):
            if be_id == "Chest":
                chest_count += 1
            else:
                barrel_count += 1
            seen_slots = set()
            max_slot = 26
            items = be["Items"].items
            _require(len(items) >= 1, f"Empty loot container {be_id} at {(x,y,z)}")
            for item in items:
                slot = item["Slot"].value
                item_name = item["Name"].value
                item_count = item["Count"].value
                _require(0 <= slot <= max_slot, f"Invalid slot {slot} in {be_id} at {(x,y,z)}")
                _require(slot not in seen_slots, f"Duplicate slot {slot} in {be_id} at {(x,y,z)}")
                seen_slots.add(slot)
                _require(1 <= item_count <= 64, f"Invalid stack count {item_count} for {item_name} at {(x,y,z)}")
                if _is_stack_limit_1(item_name):
                    _require(item_count == 1, f"Item {item_name} exceeds Bedrock max stack 1: got {item_count} at {(x,y,z)}")
                elif _is_stack_limit_16(item_name):
                    _require(item_count <= 16, f"Item {item_name} exceeds Bedrock max stack 16: got {item_count} at {(x,y,z)}")
                loot_stacks += 1
                if "tag" in item and "ench" in item["tag"]:
                    for e in item["tag"]["ench"].items:
                        eid = e["id"].value
                        _require(eid in VALID_ENCH_IDS, f"Invalid enchant ID {eid}")
        elif be_id == "MobSpawner":
            spawner_count += 1
            ent_id = be["EntityIdentifier"].value
            _require(ent_id in ("minecraft:pillager", "minecraft:vindicator"), f"Unexpected spawner entity: {ent_id}")
            spawner_entities.append(ent_id)
        elif be_id == "Banner":
            banner_count += 1
            _require(be["Type"].value == 1, f"Expected ominous banner Type=1 at {(x,y,z)}, got {be['Type'].value}")

    # Also verify no orphaned containers/spawners/banners lack block_entity_data
    for flat, pid in enumerate(primary):
        bname = palette[pid]["name"].value
        if bname in ("minecraft:chest", "minecraft:barrel", "minecraft:mob_spawner", "minecraft:standing_banner", "minecraft:wall_banner"):
            _require(str(flat) in bpd, f"Missing block_entity_data for {bname} at {unflatten_index(flat)}")

    # Structural attachment checks (banners, ladders, lanterns, bell, campfires)
    face_back_offset = {
        FACE_NORTH: (0, 0, 1),   # attached to south neighbor
        FACE_SOUTH: (0, 0, -1),  # attached to north neighbor
        FACE_WEST: (1, 0, 0),    # attached to east neighbor
        FACE_EAST: (-1, 0, 0),   # attached to west neighbor
    }
    for flat, pid in enumerate(primary):
        x, y, z = unflatten_index(flat)
        entry = palette[pid]
        bname = entry["name"].value
        states = entry["states"]

        def _neighbor_entry(nx: int, ny: int, nz: int) -> Optional[TagCompound]:
            if not (0 <= nx < SIZE_X and 0 <= ny < SIZE_Y and 0 <= nz < SIZE_Z):
                return None
            return palette[primary[flat_index(nx, ny, nz)]]

        def _neighbor_name(nx: int, ny: int, nz: int) -> str:
            ent = _neighbor_entry(nx, ny, nz)
            return "minecraft:air" if ent is None else ent["name"].value

        if bname == "minecraft:wall_banner":
            fdir = states["facing_direction"].value
            dx, dy, dz = face_back_offset[fdir]
            anchor = _neighbor_name(x + dx, y + dy, z + dz)
            _require(anchor in SOLID_LANTERN_SUPPORT or anchor == "minecraft:iron_bars",
                     f"Unsupported wall_banner at {(x,y,z)} (facing {fdir}, anchor {anchor})")
        elif bname == "minecraft:ladder":
            fdir = states["facing_direction"].value
            dx, dy, dz = face_back_offset[fdir]
            anchor = _neighbor_name(x + dx, y + dy, z + dz)
            _require(anchor in SOLID_LANTERN_SUPPORT,
                     f"Unsupported ladder at {(x,y,z)} (facing {fdir}, anchor {anchor})")
        elif bname == "minecraft:standing_banner":
            below = _neighbor_name(x, y - 1, z)
            _require(below in SOLID_LANTERN_SUPPORT, f"Unsupported standing_banner at {(x,y,z)} (below {below})")
        elif bname in ("minecraft:lantern", "minecraft:soul_lantern"):
            hanging = states["hanging"].value == 1
            support = _neighbor_entry(x, y + 1, z) if hanging else _neighbor_entry(x, y - 1, z)
            _require(support is not None and _has_valid_lantern_support(support, hanging),
                     f"Invalid {'hanging' if hanging else 'standing'} support for {bname} at {(x,y,z)}: "
                     f"{None if support is None else support['name'].value}")
        elif bname == "minecraft:bell":
            above = _neighbor_name(x, y + 1, z)
            _require(above in SOLID_LANTERN_SUPPORT, f"Unsupported bell at {(x,y,z)} (above {above})")
        elif bname in ("minecraft:campfire", "minecraft:soul_campfire"):
            below = _neighbor_name(x, y - 1, z)
            _require(below in SOLID_LANTERN_SUPPORT, f"Unsupported campfire at {(x,y,z)} (below {below})")

    # Stats & count enforcement BEFORE printing PASSED
    counts = Counter(palette[pid]["name"].value for pid in primary)
    non_air = VOLUME - counts.get("minecraft:air", 0)
    deepslate_blocks = sum(c for name, c in counts.items() if "deepslate" in name)
    deepslate_pct = (deepslate_blocks / non_air) * 100.0 if non_air else 0.0

    _require(deepslate_pct >= 50.0, f"Deepslate coverage below 50%: {deepslate_pct:.1f}%")
    _require(chest_count + barrel_count >= 17, f"Expected at least 17 loot containers, got {chest_count + barrel_count}")
    _require(spawner_count == 2 and sorted(spawner_entities) == ["minecraft:pillager", "minecraft:vindicator"],
             f"Expected 1 pillager and 1 vindicator spawner, got {spawner_entities}")
    _require(banner_count == 19, f"Expected exactly 19 ominous banners, got {banner_count}")

    print("=== VALIDATION PASSED ===")
    print(f"File: {label} ({len(raw):,} bytes)")
    print(f"Dimensions: {SIZE_X} x {SIZE_Y} x {SIZE_Z} ({VOLUME:,} blocks)")
    print(f"Palette entries: {len(palette)}")
    print(f"Non-air blocks: {non_air:,}")
    print(f"Deepslate blocks: {deepslate_blocks:,} ({deepslate_pct:.1f}% of non-air)")
    print(f"Containers: {chest_count} chests + {barrel_count} barrels = {chest_count + barrel_count} total ({loot_stacks} loot stacks)")
    print(f"Mob Spawners: {spawner_count} ({', '.join(sorted(spawner_entities))})")
    print(f"Ominous Banners: {banner_count}")
    return root


def validate_roundtrip(path: str) -> TagCompound:
    with open(path, "rb") as f:
        raw = f.read()
    return validate_roundtrip_bytes(raw, path)


def _glyph(name: str) -> str:
    if name == "minecraft:air":
        return "."
    if "deepslate" in name:
        if "stairs" in name:
            return "/"
        if "slab" in name:
            return "-"
        if "wall" in name:
            return "w"
        if "chiseled" in name:
            return "C"
        return "#"
    if name == "minecraft:obsidian":
        return "O"
    if name == "minecraft:crying_obsidian":
        return "Q"
    if name in ("minecraft:emerald_block", "minecraft:gold_block", "minecraft:iron_block"):
        return "$"
    if name == "minecraft:chest":
        return "X"
    if name == "minecraft:barrel":
        return "B"
    if name == "minecraft:mob_spawner":
        return "S"
    if name in ("minecraft:standing_banner", "minecraft:wall_banner"):
        return "!"
    if name in ("minecraft:dark_oak_door", "minecraft:iron_door"):
        return "D"
    if name == "minecraft:dark_oak_trapdoor":
        return "T"
    if name == "minecraft:ladder":
        return "H"
    if name == "minecraft:iron_bars":
        return "|"
    if name in ("minecraft:lantern", "minecraft:soul_lantern"):
        return "*"
    if name in ("minecraft:campfire", "minecraft:soul_campfire"):
        return "F"
    if name == "minecraft:bell":
        return "G"
    if name == "minecraft:log2":
        return "L"
    if name == "minecraft:planks":
        return "="
    if name == "minecraft:carpet":
        return ":"
    if name == "minecraft:wool":
        return "M"
    if name == "minecraft:tnt":
        return "!"
    if name == "minecraft:bookshelf":
        return "K"
    if name == "minecraft:enchanting_table":
        return "E"
    if name == "minecraft:cartography_table":
        return "W"
    if name == "minecraft:dark_oak_stairs":
        return "h"
    if name == "minecraft:gilded_blackstone":
        return "g"
    return "o"


def print_slices(b: StructureBuilder) -> None:
    for label, y in [
        ("Underground Vault (y=1)", 1),
        ("Courtyard & Great Hall (y=5)", 5),
        ("War Room & Evoker Library (y=11)", 11),
        ("Belfry (y=17)", 17),
    ]:
        print(f"\n--- {label} (z=0 top -> z=32 bottom) ---")
        for z in range(SIZE_Z):
            row = "".join(_glyph(b.get(x, y, z)[0]) for x in range(SIZE_X))
            print(f"{z:02d} {row}")

    print("\n--- South Front Elevation (outermost solid block looking North, y=26 top -> y=0 bottom) ---")
    for y in range(SIZE_Y - 1, -1, -1):
        chars = []
        for x in range(SIZE_X):
            g = "."
            for z in range(SIZE_Z - 1, -1, -1):
                name, _ = b.get(x, y, z)
                if name != "minecraft:air":
                    g = _glyph(name)
                    break
            chars.append(g)
        print(f"{y:02d} {''.join(chars)}")


def main() -> None:
    default_out = Path(__file__).resolve().parents[1] / "bedrock" / "structures" / "deepslate_illager_base.mcstructure"
    parser = argparse.ArgumentParser(description="Build and validate the 33x27x33 Bedrock Deepslate Illager Citadel .mcstructure.")
    parser.add_argument(
        "--output",
        type=Path,
        default=default_out,
        help=f"Output .mcstructure path (default: {default_out})",
    )
    args = parser.parse_args()
    out_path = args.output
    out_path.parent.mkdir(parents=True, exist_ok=True)

    builder = StructureBuilder(SIZE_X, SIZE_Y, SIZE_Z)
    loot = build_loot_tables()

    build_foundation_and_vault(builder, loot)
    build_curtain_wall(builder)
    build_watchtowers(builder, loot)
    build_gatehouse(builder, loot)
    build_courtyard(builder, loot)
    build_keep(builder, loot)
    builder.compute_wall_connections()

    root_nbt = builder.to_mcstructure_nbt()
    binary = encode_nbt_le(root_nbt, root_name="")

    # Validate serialized bytes strictly BEFORE writing the output file.
    validate_roundtrip_bytes(binary, str(out_path))

    with open(out_path, "wb") as f:
        f.write(binary)

    print_slices(builder)


if __name__ == "__main__":
    main()
