package dev.infinityhub.geyser;

import java.util.LinkedHashMap;
import java.util.Map;
import net.kyori.adventure.key.Key;
import org.geysermc.geyser.item.type.Item;
import org.geysermc.geyser.registry.java.BuiltInJavaRegistries;

/** Checks the entire native registry without modifying its frozen entries. */
final class NativeItemsSnapshot {
    static int size() { return BuiltInJavaRegistries.ITEM.size(); }

    static Item find(String name) {
        return BuiltInJavaRegistries.ITEM.get(Key.key(name)).orElse(null);
    }

    static Map<Integer, Item> capture() {
        Map<Integer, Item> result = new LinkedHashMap<>();
        BuiltInJavaRegistries.ITEM.forEachEntry(entry -> {
            Item item = entry.data();
            if (item == null || item.javaId() != entry.id() || !item.javaKey().equals(entry.key())
                    || BuiltInJavaRegistries.ITEM.getOrThrow(entry.id()) != item
                    || BuiltInJavaRegistries.ITEM.getOrThrow(entry.key()) != item
                    || result.put(entry.id(), item) != null) {
                throw new IllegalStateException("Native Java item registry is inconsistent");
            }
        });
        if (result.size() != size()) throw new IllegalStateException("Native Java item registry size changed");
        return Map.copyOf(result);
    }

    static void verify(Map<Integer, Item> expected) {
        Map<Integer, Item> current = capture();
        if (!current.keySet().equals(expected.keySet())) throw new IllegalStateException("Native Java item IDs changed");
        for (var entry : expected.entrySet()) {
            if (current.get(entry.getKey()) != entry.getValue())
                throw new IllegalStateException("A native Java item changed");
        }
    }
}
