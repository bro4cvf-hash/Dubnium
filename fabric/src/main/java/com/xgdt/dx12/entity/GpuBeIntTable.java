package com.xgdt.dx12.entity;

import java.util.Arrays;

/**
 * Zero-allocation open-addressing hash table keyed by fixed-width {@code int} tuples.
 */
final class GpuBeIntTable {
    private final int keyLen;
    private int[] keys;
    private int[] values; // -1 = empty
    private int mask;
    private int size;

    GpuBeIntTable(int keyLen, int initCap) {
        this.keyLen = keyLen;
        int cap = 1;
        while (cap < initCap) cap <<= 1;
        this.keys = new int[cap * keyLen];
        this.values = new int[cap];
        Arrays.fill(this.values, -1);
        this.mask = cap - 1;
    }

    int find(int[] k) {
        int slot = hash(k) & this.mask;
        while (true) {
            int v = this.values[slot];
            if (v < 0) return -1;
            if (matches(slot * this.keyLen, k)) return v;
            slot = (slot + 1) & this.mask;
        }
    }

    void insert(int[] k, int value) {
        if ((this.size + 1) * 4 >= this.values.length * 3) rehash();
        int slot = hash(k) & this.mask;
        while (this.values[slot] >= 0) slot = (slot + 1) & this.mask;
        System.arraycopy(k, 0, this.keys, slot * this.keyLen, this.keyLen);
        this.values[slot] = value;
        this.size++;
    }

    void clear() {
        Arrays.fill(this.values, -1);
        this.size = 0;
    }

    private boolean matches(int base, int[] k) {
        int[] arr = this.keys;
        for (int i = 0, n = this.keyLen; i < n; i++) {
            if (arr[base + i] != k[i]) return false;
        }
        return true;
    }

    private int hash(int[] k) {
        int h = -2128831035;
        for (int i = 0, n = this.keyLen; i < n; i++) h = (h ^ k[i]) * 16777619;
        h ^= h >>> 16;
        return h;
    }

    private void rehash() {
        int oldCap = this.values.length;
        int[] oldKeys = this.keys;
        int[] oldVals = this.values;
        int newCap = oldCap << 1;
        this.keys = new int[newCap * this.keyLen];
        this.values = new int[newCap];
        Arrays.fill(this.values, -1);
        this.mask = newCap - 1;
        for (int i = 0; i < oldCap; i++) {
            int v = oldVals[i];
            if (v < 0) continue;
            int base = i * this.keyLen;
            int h = -2128831035;
            for (int j = 0; j < this.keyLen; j++) h = (h ^ oldKeys[base + j]) * 16777619;
            int slot = (h ^ (h >>> 16)) & this.mask;
            while (this.values[slot] >= 0) slot = (slot + 1) & this.mask;
            System.arraycopy(oldKeys, base, this.keys, slot * this.keyLen, this.keyLen);
            this.values[slot] = v;
        }
    }
}
