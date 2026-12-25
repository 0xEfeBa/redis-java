package com.redisjava.datastruct;

import com.redisjava.memory.MemoryManager;

/**
 * Hash table entry for Dict.
 * Uses separate chaining for collision resolution.
 */
class DictEntry {
    final RString key;
    /** Cached hash of the key, so rehashing and lookups never hash it again. */
    final int hash;
    RedisObject value;
    long expireAtMs;    // 0 = no expiry
    long lastAccessMs;
    DictEntry next;

    DictEntry(RString key, RedisObject value, int hash) {
        this.key = key;
        this.hash = hash;
        this.value = value;
        this.expireAtMs = 0;
        this.lastAccessMs = System.currentTimeMillis();
        this.next = null;
    }
}

/**
 * Redis-style hash table with incremental rehashing.
 * <p>
 * Maintains two tables (ht0 / ht1) during resize. Each mutating operation
 * migrates one bucket from ht0 → ht1 so no single operation ever blocks
 * for O(N) time. When rehashIndex reaches the end of ht0, ht1 becomes the
 * new primary table and ht0 is discarded.
 * </p>
 * <p>
 * During rehash, reads check both tables; writes always go to ht1.
 * </p>
 */
public class Dict {

    private static final int   INITIAL_SIZE      = 16;
    private static final float LOAD_FACTOR       = 0.75f;
    /** Max empty buckets skipped in one rehashStep call (prevents long stalls). */
    private static final int   MAX_EMPTY_VISITS  = 10;

    /** Random per process, like Redis, so bucket positions cannot be predicted. */
    private static final long SIPHASH_KEY_0;
    private static final long SIPHASH_KEY_1;

    static {
        java.security.SecureRandom random = new java.security.SecureRandom();
        SIPHASH_KEY_0 = random.nextLong();
        SIPHASH_KEY_1 = random.nextLong();
    }

    /** Primary table. During rehash this is the source. */
    private DictEntry[] ht0;
    /** Rehash target table; null when not rehashing. */
    private DictEntry[] ht1;

    /** While true (AOF loading) keys never count as expired, as in Redis. */
    private boolean loading;
    /** Current bucket being migrated; -1 means no rehash in progress. */
    private int rehashIndex = -1;

    /** Total live entries across both tables. */
    private int size;

    private final MemoryManager memory;

    // ── Construction ────────────────────────────────────────────────────

    /**
     * Creates a new Dict with the given memory manager.
     *
     * @param memory The memory manager for off-heap allocation.
     */
    public Dict(MemoryManager memory) {
        this.memory = memory;
        this.ht0 = new DictEntry[INITIAL_SIZE];
        this.ht1 = null;
        this.size = 0;
    }

    // ── Public API ───────────────────────────────────────────────────────

    /**
     * Stores a key-value pair with optional expiry.
     *
     * @param key        Key bytes.
     * @param value      Value object.
     * @param expireAtMs Absolute expiry timestamp in ms (0 = no expiry).
     */
    public void put(byte[] key, RedisObject value, long expireAtMs) {
        rehashStep();

        // After load-factor check, start rehash if needed (non-blocking)
        if (!isRehashing() && size >= ht0.length * LOAD_FACTOR) {
            startRehash();
        }

        // Always write to the active (newest) table
        DictEntry[] target = isRehashing() ? ht1 : ht0;
        int h = hash(key);
        int index = h & (target.length - 1);

        // If key already exists in either table, update in place
        DictEntry existing = findEntry(key, h);
        if (existing != null) {
            if (existing.value != value) {
                existing.value.free(memory);
            }
            existing.value = value;
            existing.expireAtMs = expireAtMs;
            existing.lastAccessMs = System.currentTimeMillis();
            return;
        }

        // New entry — insert at head of chain in target table
        RString keyStr = new RString(key, memory);
        DictEntry newEntry = new DictEntry(keyStr, value, h);
        newEntry.expireAtMs = expireAtMs;
        newEntry.next = target[index];
        target[index] = newEntry;
        size++;
    }

    /**
     * Stores a key-value pair without expiry.
     *
     * @param key   Key bytes.
     * @param value Value object.
     */
    public void put(byte[] key, RedisObject value) {
        put(key, value, 0);
    }

    /**
     * Retrieves the value for a key, evicting it if expired.
     *
     * @param key Key bytes.
     * @return The RedisObject, or null if not found or expired.
     */
    public RedisObject get(byte[] key) {
        rehashStep();
        long now = System.currentTimeMillis();

        // Search ht0 first
        int h = hash(key);
        int idx0 = h & (ht0.length - 1);
        DictEntry prev = null;
        DictEntry entry = ht0[idx0];
        while (entry != null) {
            if (entry.hash == h && entry.key.equals(key)) {
                if (isExpired(entry, now)) {
                    removeEntryFrom(ht0, idx0, prev, entry);
                    return null;
                }
                entry.lastAccessMs = now;
                return entry.value;
            }
            prev = entry;
            entry = entry.next;
        }

        // If rehashing, also search ht1
        if (isRehashing()) {
            int idx1 = h & (ht1.length - 1);
            prev = null;
            entry = ht1[idx1];
            while (entry != null) {
                if (entry.hash == h && entry.key.equals(key)) {
                    if (isExpired(entry, now)) {
                        removeEntryFrom(ht1, idx1, prev, entry);
                        return null;
                    }
                    entry.lastAccessMs = now;
                    return entry.value;
                }
                prev = entry;
                entry = entry.next;
            }
        }
        return null;
    }

    /**
     * Removes a key from the dictionary.
     *
     * @param key Key bytes.
     * @return true if the key was found and removed.
     */
    public boolean remove(byte[] key) {
        rehashStep();

        int h = hash(key);
        if (removeFrom(ht0, key, h)) return true;
        if (isRehashing() && removeFrom(ht1, key, h)) return true;
        return false;
    }

    /**
     * Sets an absolute expiry timestamp for a key.
     *
     * @param key        Key bytes.
     * @param expireAtMs Absolute timestamp in ms.
     * @return true if the key exists and expiry was set.
     */
    public boolean setExpireAt(byte[] key, long expireAtMs) {
        DictEntry e = findEntry(key);
        if (e == null) return false;
        e.expireAtMs = expireAtMs;
        return true;
    }

    /**
     * Returns remaining TTL in milliseconds.
     *
     * @param key   Key bytes.
     * @param nowMs Current time in ms.
     * @return -2 if key absent/expired, -1 if no expiry, otherwise remaining ms.
     */
    public long ttlMs(byte[] key, long nowMs) {
        DictEntry e = findEntryRaw(key);
        if (e == null) return -2;
        if (isExpired(e, nowMs)) {
            remove(key);
            return -2;
        }
        if (e.expireAtMs == 0) return -1;
        return Math.max(0, e.expireAtMs - nowMs);
    }

    /**
     * Returns the absolute expiry time of a live key.
     *
     * @param key   Key bytes.
     * @param nowMs Current time in ms.
     * @return 0 if the key has no expiry or does not exist, otherwise the expiry in ms since epoch.
     */
    public long expireAtMs(byte[] key, long nowMs) {
        long ttl = ttlMs(key, nowMs);
        if (ttl < 0) return 0;
        DictEntry e = findEntryRaw(key);
        return e == null ? 0 : e.expireAtMs;
    }

    /**
     * Clears expiry for a key.
     *
     * @param key Key bytes.
     * @return true if key exists and expiry was cleared.
     */
    public boolean clearExpire(byte[] key) {
        DictEntry e = findEntry(key);
        if (e == null) return false;
        e.expireAtMs = 0;
        return true;
    }

    /**
     * Clears expiry only if the key currently has one (Redis PERSIST semantics).
     *
     * @param key Key bytes.
     * @return true if key existed and had an expiry that was removed.
     */
    public boolean persistIfHasExpire(byte[] key) {
        DictEntry e = findEntry(key);
        if (e == null || e.expireAtMs == 0) return false;
        e.expireAtMs = 0;
        return true;
    }

    /**
     * Samples up to {@code samples} entries and removes expired ones.
     *
     * @param samples Max entries to inspect.
     * @param nowMs   Current time in ms.
     * @return Number of keys expired.
     */
    public int expireSample(int samples, long nowMs) {
        if (samples <= 0 || size == 0) return 0;

        int expired = 0;
        int inspected = 0;
        int idx = (int) (nowMs % ht0.length);

        // Scan ht0
        expired += scanForExpiry(ht0, idx, samples - expired, nowMs);
        inspected += Math.min(samples, ht0.length);

        // Scan ht1 if rehashing and budget remains
        if (isRehashing() && expired < samples) {
            int idx1 = (int) (nowMs % ht1.length);
            expired += scanForExpiry(ht1, idx1, samples - expired, nowMs);
        }

        return expired;
    }

    /**
     * Evicts one key using approximate LRU sampling.
     *
     * @param samples Number of samples.
     * @param nowMs   Current time in ms.
     * @return true if a key was evicted.
     */
    public boolean evictOneLru(int samples, long nowMs) {
        return evictOneLru(samples, nowMs, false) != null;
    }

    /**
     * Evicts the least recently used of a sample of keys.
     *
     * @param samples      Number of keys to sample.
     * @param nowMs        Current time in ms.
     * @param volatileOnly true to consider only keys with a TTL ({@code volatile-lru}).
     * @return The evicted key, or null if no eligible key exists.
     */
    public byte[] evictOneLru(int samples, long nowMs, boolean volatileOnly) {
        if (samples <= 0 || size == 0) return null;

        // Like Redis's dictGetSomeKeys: walk consecutive buckets from a random
        // start until `samples` candidates are seen (at most samples*10 buckets).
        // Independent random probes could miss the oldest key in a small table.
        long rnd = xorshift64(nowMs ^ 0x9E3779B97F4A7C15L ^ System.nanoTime());
        int start = (int) rnd;
        int maxBuckets = Math.max(samples * 10, 16);

        int[] found = new int[1];
        DictEntry best = scanForLru(ht0, start, samples, maxBuckets, nowMs, volatileOnly, null, found);
        boolean bestInHt0 = true;
        if (isRehashing()) {
            DictEntry inHt1 = scanForLru(ht1, start, samples, maxBuckets, nowMs, volatileOnly, best, found);
            if (inHt1 != best) {
                best = inHt1;
                bestInHt0 = false;
            }
        }

        if (best == null && found[0] == 0) {
            // Nothing eligible in the window (sparse table, or few volatile keys):
            // walk the whole table so an eligible key is never missed.
            found[0] = 0;
            best = scanForLru(ht0, start, samples, Integer.MAX_VALUE, nowMs, volatileOnly, null, found);
            bestInHt0 = true;
            if (isRehashing()) {
                DictEntry inHt1 = scanForLru(ht1, start, samples, Integer.MAX_VALUE, nowMs, volatileOnly, best, found);
                if (inHt1 != best) {
                    best = inHt1;
                    bestInHt0 = false;
                }
            }
        }

        if (best == null) return null;

        byte[] key = best.key.getBytes();
        DictEntry[] table = bestInHt0 ? ht0 : ht1;
        return removeFrom(table, key, best.hash) ? key : null;
    }

    private static boolean isEvictable(DictEntry entry, long nowMs, boolean volatileOnly) {
        boolean live = entry.expireAtMs == 0 || entry.expireAtMs > nowMs;
        return live && (!volatileOnly || entry.expireAtMs > 0);
    }

    /**
     * Walks up to {@code maxBuckets} buckets of {@code table} from {@code start},
     * looking at up to {@code limit} eligible entries in total ({@code found}), and returns the least recently used one (or {@code best} if older).
     */
    private static DictEntry scanForLru(DictEntry[] table, int start, int limit, int maxBuckets,
                                        long nowMs, boolean volatileOnly, DictEntry best, int[] found) {
        if (table == null || found[0] >= limit) return best;
        int mask = table.length - 1;
        int buckets = Math.min(table.length, maxBuckets);
        for (int n = 0; n < buckets && found[0] < limit; n++) {
            DictEntry entry = table[(start + n) & mask];
            while (entry != null) {
                if (isEvictable(entry, nowMs, volatileOnly)) {
                    found[0]++;
                    if (best == null || entry.lastAccessMs < best.lastAccessMs) {
                        best = entry;
                    }
                }
                entry = entry.next;
            }
        }
        return best;
    }

    /** @return Number of live entries. */
    public int size() {
        return size;
    }

    /** @return The memory manager used by this dictionary. */
    public MemoryManager getMemoryManager() {
        return memory;
    }

    /** @return true if an incremental rehash is currently in progress. */
    public boolean isRehashing() {
        return rehashIndex >= 0;
    }

    /**
     * Returns an iterable snapshot of all non-expired entries.
     * Not thread-safe; do not modify during iteration.
     */
    public Iterable<Entry> entries() {
        return () -> new java.util.Iterator<Entry>() {
            private int tableIdx   = 0;   // 0 = ht0, 1 = ht1
            private int bucketIdx  = 0;
            private DictEntry cur  = null;
            private DictEntry next = advance();

            private DictEntry advance() {
                // Continue from current chain
                if (cur != null && cur.next != null) {
                    cur = cur.next;
                    return cur;
                }
                // Move to next bucket in current table
                DictEntry[] active = (tableIdx == 0) ? ht0 : ht1;
                while (bucketIdx < active.length) {
                    DictEntry e = active[bucketIdx++];
                    if (e != null) { cur = e; return e; }
                }
                // Switch to ht1 if rehashing and not done
                if (tableIdx == 0 && isRehashing()) {
                    tableIdx = 1;
                    bucketIdx = 0;
                    active = ht1;
                    while (bucketIdx < active.length) {
                        DictEntry e = active[bucketIdx++];
                        if (e != null) { cur = e; return e; }
                    }
                }
                return null;
            }

            @Override public boolean hasNext() { return next != null; }

            @Override public Entry next() {
                if (next == null) throw new java.util.NoSuchElementException();
                final DictEntry captured = next;
                next = advance();
                return new Entry() {
                    @Override public RString getKey()       { return captured.key; }
                    @Override public RedisObject getValue() { return captured.value; }
                };
            }
        };
    }

    /**
     * Returns the keys that have not expired, in table order.
     *
     * @param nowMs Current time in ms.
     * @return Copies of the live keys.
     */
    public java.util.List<byte[]> liveKeys(long nowMs) {
        java.util.List<byte[]> keys = new java.util.ArrayList<>(size);
        collectLive(ht0, nowMs, keys);
        if (isRehashing()) collectLive(ht1, nowMs, keys);
        return keys;
    }

    private void collectLive(DictEntry[] table, long nowMs, java.util.List<byte[]> out) {
        for (DictEntry e : table) {
            for (; e != null; e = e.next) {
                if (!isExpired(e, nowMs)) out.add(e.key.getBytes());
            }
        }
    }

    /** Receives one live entry from {@link #forEachLive}. */
    public interface EntryVisitor {
        void visit(byte[] key, RedisObject value, long expireAtMs) throws java.io.IOException;
    }

    /**
     * Visits every entry that has not expired, without touching its LRU clock
     * (used by the AOF rewrite, which must not make every key look recent).
     */
    public void forEachLive(long nowMs, EntryVisitor visitor) throws java.io.IOException {
        visitLive(ht0, nowMs, visitor);
        if (isRehashing()) visitLive(ht1, nowMs, visitor);
    }

    private void visitLive(DictEntry[] table, long nowMs, EntryVisitor visitor) throws java.io.IOException {
        for (DictEntry e : table) {
            for (; e != null; e = e.next) {
                if (!isExpired(e, nowMs)) visitor.visit(e.key.getBytes(), e.value, e.expireAtMs);
            }
        }
    }

    /**
     * Moves a value and its expiry from one key to another, replacing any value
     * the destination held.
     *
     * @param src Source key.
     * @param dst Destination key.
     * @return false if the source key does not exist.
     */
    public boolean rename(byte[] src, byte[] dst) {
        DictEntry e = findEntry(src);
        if (e == null) return false;
        if (java.util.Arrays.equals(src, dst)) return true;
        RedisObject value = e.value;
        long expireAtMs = e.expireAtMs;
        detach(src);
        put(dst, value, expireAtMs);
        return true;
    }

    /** Unlinks an entry and frees its key, but leaves its value alone. */
    private void detach(byte[] key) {
        int h = hash(key);
        for (DictEntry[] table : isRehashing() ? new DictEntry[][]{ht0, ht1} : new DictEntry[][]{ht0}) {
            int idx = h & (table.length - 1);
            DictEntry prev = null;
            for (DictEntry e = table[idx]; e != null; prev = e, e = e.next) {
                if (e.key.equals(key)) {
                    if (prev == null) table[idx] = e.next; else prev.next = e.next;
                    e.key.free(memory);
                    size--;
                    return;
                }
            }
        }
    }

    /**
     * Removes all entries and releases off-heap memory.
     */
    public void clear() {
        clearTable(ht0);
        if (ht1 != null) clearTable(ht1);
        ht0 = new DictEntry[INITIAL_SIZE];
        ht1 = null;
        rehashIndex = -1;
        size = 0;
    }

    // ── Entry interface (public iteration) ───────────────────────────────

    public interface Entry {
        RString getKey();
        RedisObject getValue();
    }

    // ── Incremental rehash internals ─────────────────────────────────────

    /**
     * Starts a new rehash: allocates ht1 at double the current capacity.
     */
    private void startRehash() {
        ht1 = new DictEntry[ht0.length * 2];
        rehashIndex = 0;
    }

    /**
     * Migrates one bucket from ht0 to ht1. Skips empty buckets (up to
     * MAX_EMPTY_VISITS) so callers incur at most a small, bounded cost.
     */
    private void rehashStep() {
        if (!isRehashing()) return;

        int emptyVisits = 0;
        while (rehashIndex < ht0.length) {
            if (ht0[rehashIndex] == null) {
                rehashIndex++;
                if (++emptyVisits >= MAX_EMPTY_VISITS) return;
                continue;
            }
            // Migrate all entries in this bucket
            DictEntry entry = ht0[rehashIndex];
            while (entry != null) {
                DictEntry next = entry.next;
                int idx1 = entry.hash & (ht1.length - 1);
                entry.next = ht1[idx1];
                ht1[idx1] = entry;
                entry = next;
            }
            ht0[rehashIndex] = null;
            rehashIndex++;
            return; // one bucket per call
        }
        // Rehash complete
        finishRehash();
    }

    /** Replaces ht0 with ht1 and resets rehash state. */
    private void finishRehash() {
        ht0 = ht1;
        ht1 = null;
        rehashIndex = -1;
    }

    /**
     * Turns loading mode on or off. While loading, expired keys are kept so that
     * replayed commands see the same data they saw when they first ran.
     *
     * @param loading true while the AOF is being replayed.
     */
    public void setLoading(boolean loading) {
        this.loading = loading;
    }

    /** @return true while the AOF is being replayed. */
    public boolean isLoading() {
        return loading;
    }

    private boolean isExpired(DictEntry entry, long nowMs) {
        return !loading && entry.expireAtMs > 0 && entry.expireAtMs <= nowMs;
    }

    // ── Private helpers ──────────────────────────────────────────────────

    /**
     * Finds an entry by key across both tables (respects lazy expiry).
     * Returns null if not found or expired.
     */
    private DictEntry findEntry(byte[] key) {
        return findEntry(key, hash(key));
    }

    private DictEntry findEntry(byte[] key, int h) {
        long now = System.currentTimeMillis();
        DictEntry e = findInTable(ht0, key, h);
        if (e == null && isRehashing()) e = findInTable(ht1, key, h);
        if (e != null && isExpired(e, now)) {
            remove(key);
            return null;
        }
        return e;
    }

    /**
     * Like findEntry but skips expiry check (used by ttlMs to avoid recursion).
     */
    private DictEntry findEntryRaw(byte[] key) {
        int h = hash(key);
        DictEntry e = findInTable(ht0, key, h);
        if (e == null && isRehashing()) e = findInTable(ht1, key, h);
        return e;
    }

    private DictEntry findInTable(DictEntry[] table, byte[] key, int h) {
        int idx = h & (table.length - 1);
        DictEntry entry = table[idx];
        while (entry != null) {
            if (entry.hash == h && entry.key.equals(key)) return entry;
            entry = entry.next;
        }
        return null;
    }

    /** Removes an entry from a specific table by key. */
    private boolean removeFrom(DictEntry[] table, byte[] key, int h) {
        int idx = h & (table.length - 1);
        DictEntry entry = table[idx];
        DictEntry prev = null;
        while (entry != null) {
            if (entry.hash == h && entry.key.equals(key)) {
                removeEntryFrom(table, idx, prev, entry);
                return true;
            }
            prev = entry;
            entry = entry.next;
        }
        return false;
    }

    private void removeEntryFrom(DictEntry[] table, int idx, DictEntry prev, DictEntry entry) {
        if (prev == null) {
            table[idx] = entry.next;
        } else {
            prev.next = entry.next;
        }
        entry.key.free(memory);
        entry.value.free(memory);
        size--;
    }

    /**
     * Scans up to {@code budget} entries starting from {@code startIdx},
     * removing expired ones.
     */
    private int scanForExpiry(DictEntry[] table, int startIdx, int budget, long nowMs) {
        int expired = 0;
        int inspected = 0;
        int bucketsScanned = 0;
        int idx = startIdx % table.length;

        // Stop when we have inspected 'budget' entries OR scanned the entire table,
        // whichever comes first.  Without the table-length guard, an empty (or
        // fully-expired) table would cause an infinite loop because 'inspected' is
        // only incremented per entry, not per bucket.
        while (inspected < budget && bucketsScanned < table.length) {
            DictEntry entry = table[idx];
            DictEntry prev = null;
            while (entry != null && inspected < budget) {
                inspected++;
                DictEntry next = entry.next;
                if (isExpired(entry, nowMs)) {
                    removeEntryFrom(table, idx, prev, entry);
                    expired++;
                    entry = next;
                    continue;
                }
                prev = entry;
                entry = next;
            }
            idx = (idx + 1) % table.length;
            bucketsScanned++;
        }
        return expired;
    }

    private void clearTable(DictEntry[] table) {
        for (DictEntry entry : table) {
            while (entry != null) {
                DictEntry next = entry.next;
                entry.key.free(memory);
                entry.value.free(memory);
                entry = next;
            }
        }
    }

    private int hash(byte[] key) {
        long h = SipHash.hash12(key, SIPHASH_KEY_0, SIPHASH_KEY_1);
        return (int) (h ^ (h >>> 32));
    }

    private static long xorshift64(long x) {
        x ^= (x << 13);
        x ^= (x >>> 7);
        x ^= (x << 17);
        return x;
    }
}
