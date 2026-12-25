package com.redisjava.datastruct;

import com.redisjava.memory.MemoryManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.nio.ByteBuffer;
import java.util.HashMap;

/**
 * Probabilistic skip-list for the Redis Sorted Set (ZSET) data structure.
 *
 * <h3>Design</h3>
 * <ul>
 *   <li>Maximum level: 32 (enough for 2^32 elements).</li>
 *   <li>Level-up probability: 0.25 (lower than Redis's 0.25, same trade-off).</li>
 *   <li>Node members are raw {@code byte[]}; scores are {@code double}.</li>
 *   <li>All operations are O(log N) expected.</li>
 * </ul>
 *
 * <h3>Supported operations</h3>
 * <ul>
 *   <li>ZADD  – insert/update (score, member), returns 1 if new, 0 if updated</li>
 *   <li>ZREM  – remove by member</li>
 *   <li>ZSCORE – get score of member</li>
 *   <li>ZRANK  – 0-based rank of member (ascending by score)</li>
 *   <li>ZRANGE – slice [start, stop] (0-based, ascending by score)</li>
 *   <li>ZCARD  – number of elements</li>
 * </ul>
 */
public class SkipList {

    // ── Constants ─────────────────────────────────────────────────────────

    private static final int MAX_LEVEL = 32;
    private static final double P = 0.25;
    private static final int NODE_OVERHEAD = 48;
    /** Extra cost per member for the member → node index. */
    private static final int INDEX_OVERHEAD = 48;

    // ── Inner types ───────────────────────────────────────────────────────

    static final class Node {
        final byte[] member;
        final double score;
        Node backward;
        final Node[] forward;   // forward[i] = next node at level i
        final long[] span;      // span[i]    = nodes skipped by forward[i]

        Node(byte[] member, double score, int level) {
            this.member  = member;
            this.score   = score;
            this.forward = new Node[level];
            this.span    = new long[level];
        }
    }

    // ── State ─────────────────────────────────────────────────────────────

    /** Skiplist ordered by (score, member), with spans for O(log n) ranks, as in Redis. */
    private final Node header;
    private Node tail;
    private int level;
    private int size;
    /** member → node, for O(1) score lookups (Redis keeps the same dict). */
    private final HashMap<ByteBuffer, Node> index = new HashMap<>();

    private final Random rng = new Random();

    // ── Memory accounting ─────────────────────────────────────────────────

    private final MemoryManager memory;
    private long chargedBytes;

    private void account(long delta) {
        if (memory != null) {
            memory.charge(delta);
            chargedBytes += delta;
        }
    }

    public void releaseMemory() {
        if (memory != null && chargedBytes != 0) {
            memory.discharge(chargedBytes);
            chargedBytes = 0;
        }
    }

    public long getChargedBytes() {
        return chargedBytes;
    }

    // ── Construction ──────────────────────────────────────────────────────

    public SkipList() {
        this(null);
    }

    public SkipList(MemoryManager memory) {
        this.memory = memory;
        this.header = new Node(null, Double.NEGATIVE_INFINITY, MAX_LEVEL);
        this.level  = 1;
        this.size   = 0;
    }

    // ── Public API ────────────────────────────────────────────────────────

    /**
     * Inserts or updates a (score, member) pair.
     *
     * @return 1 if a new element was inserted, 0 if an existing one was updated.
     */
    public int zadd(double score, byte[] member) {
        Node existing = index.get(ByteBuffer.wrap(member));
        if (existing != null) {
            if (existing.score != score) {
                deleteNode(existing);
                insertNew(score, existing.member);
            }
            return 0;
        }
        insertNew(score, member);
        return 1;
    }

    /** Adds only if the member is new (ZADD NX). */
    public int zaddNx(double score, byte[] member) {
        if (index.containsKey(ByteBuffer.wrap(member))) return 0;
        insertNew(score, member);
        return 1;
    }

    /** Updates only if the member exists (ZADD XX). */
    public int zaddXx(double score, byte[] member) {
        if (!index.containsKey(ByteBuffer.wrap(member))) return 0;
        zadd(score, member);
        return 1;
    }

    public boolean zrem(byte[] member) {
        Node node = index.get(ByteBuffer.wrap(member));
        if (node == null) return false;
        deleteNode(node);
        return true;
    }

    /** @return the score, or {@link Double#NaN} if the member is not there. */
    public double zscore(byte[] member) {
        Node node = index.get(ByteBuffer.wrap(member));
        return node == null ? Double.NaN : node.score;
    }

    /** @return the 0-based rank in ascending order, or -1. */
    public long zrank(byte[] member) {
        Node node = index.get(ByteBuffer.wrap(member));
        if (node == null) return -1;
        long rank = 0;
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && cmp(x.forward[i], node.score, node.member) <= 0) {
                rank += x.span[i];
                x = x.forward[i];
            }
            if (x == node) return rank - 1;
        }
        return rank - 1;
    }

    public ZEntry[] zrange(long start, long stop) {
        if (size == 0) return new ZEntry[0];

        long s = start < 0 ? Math.max(0, size + start) : start;
        long e = stop  < 0 ? size + stop                 : stop;

        if (s >= size || e < 0 || s > e) return new ZEntry[0];
        e = Math.min(e, size - 1);

        int count = (int) (e - s + 1);
        ZEntry[] result = new ZEntry[count];
        Node cur = byRank(s + 1);
        for (int ri = 0; ri < count; ri++, cur = cur.forward[0]) {
            result[ri] = new ZEntry(cur.member, cur.score);
        }
        return result;
    }

    public int zcard() {
        return size;
    }

    public ZEntry[] zrangeByScore(double min, double max, long offset, long count) {
        List<ZEntry> result = new ArrayList<>();
        long skipped = 0;
        for (Node cur = firstAtLeast(min); cur != null && cur.score <= max; cur = cur.forward[0]) {
            if (skipped < offset) {
                skipped++;
                continue;
            }
            if (count >= 0 && result.size() >= count) break;
            result.add(new ZEntry(cur.member, cur.score));
        }
        return result.toArray(new ZEntry[0]);
    }

    public long zremrangeByScore(double min, double max) {
        long removed = 0;
        Node cur = firstAtLeast(min);
        while (cur != null && cur.score <= max) {
            Node next = cur.forward[0];
            deleteNode(cur);
            removed++;
            cur = next;
        }
        return removed;
    }

    public long zcount(double min, double max) {
        long count = 0;
        for (Node cur = firstAtLeast(min); cur != null && cur.score <= max; cur = cur.forward[0]) {
            count++;
        }
        return count;
    }

    // ── Entry value object ────────────────────────────────────────────────

    public static final class ZEntry {
        public final byte[] member;
        public final double score;

        public ZEntry(byte[] member, double score) {
            this.member = member;
            this.score  = score;
        }
    }

    // ── Private helpers ───────────────────────────────────────────────────

    private static long cost(Node node) {
        return node.member.length + NODE_OVERHEAD + INDEX_OVERHEAD + 16L * node.forward.length;
    }

    /** The node at a 1-based rank. */
    private Node byRank(long rank) {
        long traversed = 0;
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && traversed + x.span[i] <= rank) {
                traversed += x.span[i];
                x = x.forward[i];
            }
            if (traversed == rank) return x;
        }
        return null;
    }

    /** The first node whose score is at least {@code min}. */
    private Node firstAtLeast(double min) {
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && x.forward[i].score < min) {
                x = x.forward[i];
            }
        }
        return x.forward[0];
    }

    private void insertNew(double score, byte[] member) {
        Node[] update = new Node[MAX_LEVEL];
        long[] rank = new long[MAX_LEVEL];
        Node x = header;

        for (int i = level - 1; i >= 0; i--) {
            rank[i] = (i == level - 1) ? 0 : rank[i + 1];
            while (x.forward[i] != null && cmp(x.forward[i], score, member) < 0) {
                rank[i] += x.span[i];
                x = x.forward[i];
            }
            update[i] = x;
        }

        int newLevel = randomLevel();
        if (newLevel > level) {
            for (int i = level; i < newLevel; i++) {
                rank[i] = 0;
                update[i] = header;
                update[i].span[i] = size;
            }
            level = newLevel;
        }

        Node node = new Node(member, score, newLevel);
        for (int i = 0; i < newLevel; i++) {
            node.forward[i] = update[i].forward[i];
            update[i].forward[i] = node;
            node.span[i] = update[i].span[i] - (rank[0] - rank[i]);
            update[i].span[i] = (rank[0] - rank[i]) + 1;
        }
        for (int i = newLevel; i < level; i++) {
            update[i].span[i]++;
        }

        node.backward = (update[0] == header) ? null : update[0];
        if (node.forward[0] != null) {
            node.forward[0].backward = node;
        } else {
            tail = node;
        }
        size++;
        index.put(ByteBuffer.wrap(member), node);
        account(cost(node));
    }

    private void deleteNode(Node node) {
        Node[] update = new Node[MAX_LEVEL];
        Node x = header;
        for (int i = level - 1; i >= 0; i--) {
            while (x.forward[i] != null && cmp(x.forward[i], node.score, node.member) < 0) {
                x = x.forward[i];
            }
            update[i] = x;
        }
        for (int i = 0; i < level; i++) {
            if (update[i].forward[i] == node) {
                update[i].span[i] += node.span[i] - 1;
                update[i].forward[i] = node.forward[i];
            } else {
                update[i].span[i] -= 1;
            }
        }
        if (node.forward[0] != null) {
            node.forward[0].backward = node.backward;
        } else {
            tail = node.backward;
        }
        while (level > 1 && header.forward[level - 1] == null) {
            level--;
        }
        size--;
        index.remove(ByteBuffer.wrap(node.member));
        account(-cost(node));
    }

    private static int cmp(Node node, double score, byte[] member) {
        if (node.score != score) {
            return Double.compare(node.score, score);
        }
        return Arrays.compare(node.member, member);
    }

    private int randomLevel() {
        int lvl = 1;
        while (lvl < MAX_LEVEL && rng.nextDouble() < P) {
            lvl++;
        }
        return lvl;
    }
}
