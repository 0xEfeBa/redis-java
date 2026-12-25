package com.redisjava.datastruct;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Reference vectors from the SipHash paper (key 00..0f, message 00..len-1). */
public class SipHashTest {

    private static final long K0 = 0x0706050403020100L;
    private static final long K1 = 0x0f0e0d0c0b0a0908L;

    private static byte[] message(int len) {
        byte[] m = new byte[len];
        for (int i = 0; i < len; i++) m[i] = (byte) i;
        return m;
    }

    @Test
    public void testSipHash24_matchesReferenceVectors() {
        assertEquals(0x726fdb47dd0e0e31L, SipHash.hash24(message(0), K0, K1));
        assertEquals(0x74f839c593dc67fdL, SipHash.hash24(message(1), K0, K1));
        assertEquals(0x93f5f5799a932462L, SipHash.hash24(message(8), K0, K1));
        assertEquals(0xa129ca6149be45e5L, SipHash.hash24(message(15), K0, K1));
        assertEquals(0x958a324ceb064572L, SipHash.hash24(message(63), K0, K1));
    }

    @Test
    public void testSipHash12_isAnotherFunction() {
        assertNotEquals(SipHash.hash24(message(15), K0, K1), SipHash.hash12(message(15), K0, K1));
        assertEquals(SipHash.hash12(message(15), K0, K1), SipHash.hash12(message(15), K0, K1));
    }
}
