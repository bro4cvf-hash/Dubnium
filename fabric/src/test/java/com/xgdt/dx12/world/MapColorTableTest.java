package com.xgdt.dx12.world;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MapColorTableTest {
    @Test
    void buildsFull256EntryTableAndMasksSignedBytes() {
        int[] table = MapColorTable.buildTable(id -> 0xFF000000 | (id * 0x010101));

        assertEquals(MapColorTable.TABLE_SIZE, table.length);
        assertEquals(0xFF000000, MapColorTable.lookup(table, 0));
        assertEquals(0xFF7F7F7F, MapColorTable.lookup(table, 127));
        // Signed byte -1 should mask to unsigned index 255.
        assertEquals(0xFFFFFFFF, MapColorTable.lookup(table, (byte) -1));
        assertEquals(0xFF808080, MapColorTable.lookup(table, (byte) -128));
        // High bits beyond 0xFF are ignored.
        assertEquals(MapColorTable.lookup(table, 42), MapColorTable.lookup(table, 42 + 512));
    }
}
