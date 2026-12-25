package com.redisjava.datastruct;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;

/**
 * SipHash keyed hash functions, used for hash-table buckets so that crafted
 * keys cannot force collisions (hash flooding).
 * <p>
 * {@link #hash12} is SipHash-1-2, the variant Redis uses for its dict; it is
 * about twice as fast as {@link #hash24} (SipHash-2-4). Both read eight bytes
 * at a time and allocate nothing.
 * </p>
 */
public final class SipHash {

    private static final VarHandle LONG_LE =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);

    private SipHash() {
    }

    /** SipHash-2-4. */
    public static long hash24(byte[] data, long k0, long k1) {
        return hash(data, k0, k1, 2, 4);
    }

    /** SipHash-1-2, as in Redis. */
    public static long hash12(byte[] data, long k0, long k1) {
        return hash(data, k0, k1, 1, 2);
    }

    private static long hash(byte[] data, long k0, long k1, int cRounds, int dRounds) {
        long v0 = 0x736f6d6570736575L ^ k0;
        long v1 = 0x646f72616e646f6dL ^ k1;
        long v2 = 0x6c7967656e657261L ^ k0;
        long v3 = 0x7465646279746573L ^ k1;

        int len = data.length;
        int end = len & ~7;
        for (int i = 0; i < end; i += 8) {
            long m = (long) LONG_LE.get(data, i);
            v3 ^= m;
            for (int r = 0; r < cRounds; r++) {
                v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
                v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
                v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
                v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
            }
            v0 ^= m;
        }

        long b = ((long) len) << 56;
        for (int i = len - 1; i >= end; i--) {
            b |= ((long) data[i] & 0xff) << ((i - end) * 8);
        }

        v3 ^= b;
        for (int r = 0; r < cRounds; r++) {
            v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
            v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
            v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
            v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
        }
        v0 ^= b;

        v2 ^= 0xff;
        for (int r = 0; r < dRounds; r++) {
            v0 += v1; v1 = Long.rotateLeft(v1, 13); v1 ^= v0; v0 = Long.rotateLeft(v0, 32);
            v2 += v3; v3 = Long.rotateLeft(v3, 16); v3 ^= v2;
            v0 += v3; v3 = Long.rotateLeft(v3, 21); v3 ^= v0;
            v2 += v1; v1 = Long.rotateLeft(v1, 17); v1 ^= v2; v2 = Long.rotateLeft(v2, 32);
        }
        return v0 ^ v1 ^ v2 ^ v3;
    }
}
