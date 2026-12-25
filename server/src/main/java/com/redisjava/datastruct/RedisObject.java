package com.redisjava.datastruct;

import com.redisjava.memory.MemoryManager;

/**
 * Wrapper for typed Redis values stored in the database.
 */
public final class RedisObject {

    public enum Type {
        STRING,
        LIST,
        HASH,
        SET,
        ZSET,
        BLOOM,
        HLL
    }

    private final Type type;
    private final Object value;

    /** Fixed on-heap size charged for bloom filters and HyperLogLogs. */
    private MemoryManager fixedMemory;
    private long fixedBytes;

    private RedisObject(Type type, Object value) {
        this.type = type;
        this.value = value;
    }

    public static RedisObject string(RString value) {
        return new RedisObject(Type.STRING, value);
    }

    public static RedisObject hash(Dict value) {
        return new RedisObject(Type.HASH, value);
    }

    public static RedisObject list(RedisList value) {
        return new RedisObject(Type.LIST, value);
    }

    public static RedisObject set(RedisSet value) {
        return new RedisObject(Type.SET, value);
    }

    public static RedisObject zset(SkipList value) {
        return new RedisObject(Type.ZSET, value);
    }

    public static RedisObject bloom(BloomFilter value) {
        return new RedisObject(Type.BLOOM, value);
    }

    /**
     * Wraps a bloom filter and counts its size in {@code memory}'s used memory.
     */
    public static RedisObject bloom(BloomFilter value, MemoryManager memory) {
        return new RedisObject(Type.BLOOM, value).chargeFixed(memory, value.sizeInBytes());
    }

    public static RedisObject hll(HyperLogLog value) {
        return new RedisObject(Type.HLL, value);
    }

    /**
     * Wraps a HyperLogLog and counts its size in {@code memory}'s used memory.
     */
    public static RedisObject hll(HyperLogLog value, MemoryManager memory) {
        return new RedisObject(Type.HLL, value).chargeFixed(memory, value.sizeInBytes());
    }

    private RedisObject chargeFixed(MemoryManager memory, long bytes) {
        if (memory != null) {
            memory.charge(bytes);
            this.fixedMemory = memory;
            this.fixedBytes = bytes;
        }
        return this;
    }

    public Type getType() {
        return type;
    }

    public Object getValue() {
        return value;
    }

    public boolean isString() {
        return type == Type.STRING;
    }

    public boolean isHash() {
        return type == Type.HASH;
    }

    public boolean isList() {
        return type == Type.LIST;
    }

    public Dict asHash() {
        if (!isHash()) {
            throw new IllegalStateException("Not a hash");
        }
        return (Dict) value;
    }

    public RedisList asList() {
        if (!isList()) {
            throw new IllegalStateException("Not a list");
        }
        return (RedisList) value;
    }

    public boolean isSet() {
        return type == Type.SET;
    }

    public RedisSet asSet() {
        if (!isSet()) {
            throw new IllegalStateException("Not a set");
        }
        return (RedisSet) value;
    }

    /** @return The name TYPE reports for this value, as in Redis. */
    public String typeName() {
        switch (type) {
            case STRING: return "string";
            case LIST:   return "list";
            case HASH:   return "hash";
            case SET:    return "set";
            case ZSET:   return "zset";
            case BLOOM:  return "MBbloom--";
            case HLL:    return "string";
            default:     return "none";
        }
    }

    public boolean isZset() {
        return type == Type.ZSET;
    }

    public SkipList asZset() {
        if (!isZset()) {
            throw new IllegalStateException("Not a zset");
        }
        return (SkipList) value;
    }

    public boolean isBloom() {
        return type == Type.BLOOM;
    }

    public BloomFilter asBloom() {
        if (!isBloom()) {
            throw new IllegalStateException("Not a bloom filter");
        }
        return (BloomFilter) value;
    }

    public boolean isHll() {
        return type == Type.HLL;
    }

    public HyperLogLog asHll() {
        if (!isHll()) {
            throw new IllegalStateException("Not a HyperLogLog");
        }
        return (HyperLogLog) value;
    }

    public void free(MemoryManager memory) {
        if (value instanceof RString) {
            ((RString) value).free(memory);
        } else if (value instanceof ZipList) {
            ((ZipList) value).free(memory);
        } else if (value instanceof Dict) {
            ((Dict) value).clear(); // Dict clears its own entries
        } else if (value instanceof RedisList) {
            ((RedisList) value).releaseMemory();
        } else if (value instanceof SkipList) {
            ((SkipList) value).releaseMemory();
        } else if (value instanceof RedisSet) {
            ((RedisSet) value).releaseMemory();
        }
        if (fixedMemory != null) {
            fixedMemory.discharge(fixedBytes);
            fixedMemory = null;
            fixedBytes = 0;
        }
    }
}
