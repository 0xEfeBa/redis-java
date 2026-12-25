package com.redisjava.command;

import java.nio.charset.StandardCharsets;

/**
 * Open-addressing table keyed by ASCII command names, matched without regard
 * to case and without allocating on lookup.
 */
final class NameTable<V> {

    private byte[][] names = new byte[64][];
    private Object[] values = new Object[64];
    private int size;

    void put(String name, V value) {
        if ((size + 1) * 2 > names.length) grow();
        insert(name.toLowerCase(java.util.Locale.ROOT).getBytes(StandardCharsets.US_ASCII), value);
    }

    private void insert(byte[] lower, Object value) {
        int mask = names.length - 1;
        int i = hash(lower, 0, lower.length) & mask;
        while (names[i] != null) {
            if (equalsIgnoreCase(names[i], lower, 0, lower.length)) {
                values[i] = value;
                return;
            }
            i = (i + 1) & mask;
        }
        names[i] = lower;
        values[i] = value;
        size++;
    }

    private void grow() {
        byte[][] oldNames = names;
        Object[] oldValues = values;
        names = new byte[oldNames.length * 2][];
        values = new Object[oldNames.length * 2];
        size = 0;
        for (int i = 0; i < oldNames.length; i++) {
            if (oldNames[i] != null) insert(oldNames[i], oldValues[i]);
        }
    }

    @SuppressWarnings("unchecked")
    V get(byte[] name, int offset, int length) {
        int mask = names.length - 1;
        int i = hash(name, offset, length) & mask;
        while (names[i] != null) {
            if (equalsIgnoreCase(names[i], name, offset, length)) return (V) values[i];
            i = (i + 1) & mask;
        }
        return null;
    }

    int size() {
        return size;
    }

    private static int lower(byte b) {
        return (b >= 'A' && b <= 'Z') ? b + 32 : b;
    }

    private static int hash(byte[] s, int offset, int length) {
        int h = 0x811c9dc5;
        for (int i = offset; i < offset + length; i++) {
            h = (h ^ lower(s[i])) * 0x01000193;
        }
        return h ^ (h >>> 16);
    }

    /** {@code lowerName} is already lower case. */
    private static boolean equalsIgnoreCase(byte[] lowerName, byte[] s, int offset, int length) {
        if (lowerName.length != length) return false;
        for (int i = 0; i < length; i++) {
            if (lowerName[i] != lower(s[offset + i])) return false;
        }
        return true;
    }
}
