package com.redisjava.datastruct;

import com.redisjava.memory.MemoryManager;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Redis SET value: an unordered collection of unique byte strings.
 * <p>
 * Members live on the heap; their size is charged to the memory manager so
 * that maxmemory and eviction see them, like {@link RedisList}.
 * </p>
 */
public class RedisSet {

    private static final int MEMBER_OVERHEAD = 48;

    /** Members in a dense array, so a random one can be picked in O(1). */
    private final ArrayList<byte[]> members = new ArrayList<>();
    /** member → its position in {@link #members}. */
    private final HashMap<ByteBuffer, Integer> positions = new HashMap<>();
    private final MemoryManager memory;
    private long chargedBytes;

    public RedisSet() {
        this(null);
    }

    public RedisSet(MemoryManager memory) {
        this.memory = memory;
    }

    private void account(long delta) {
        if (memory != null) {
            memory.charge(delta);
            chargedBytes += delta;
        }
    }

    private static long cost(byte[] member) {
        return member.length + MEMBER_OVERHEAD;
    }

    /** @return true if the member was not there before. */
    public boolean add(byte[] member) {
        byte[] copy = member.clone();
        if (positions.putIfAbsent(ByteBuffer.wrap(copy), members.size()) != null) {
            return false;
        }
        members.add(copy);
        account(cost(copy));
        return true;
    }

    /** @return true if the member was there. */
    public boolean remove(byte[] member) {
        Integer pos = positions.remove(ByteBuffer.wrap(member));
        if (pos == null) {
            return false;
        }
        removeAt(pos);
        return true;
    }

    /** Removes by position: the last member moves into the hole. */
    private byte[] removeAt(int pos) {
        byte[] removed = members.get(pos);
        byte[] last = members.remove(members.size() - 1);
        if (pos < members.size()) {
            members.set(pos, last);
            positions.put(ByteBuffer.wrap(last), pos);
        }
        account(-cost(removed));
        return removed;
    }

    public boolean contains(byte[] member) {
        return positions.containsKey(ByteBuffer.wrap(member));
    }

    public int size() {
        return members.size();
    }

    public boolean isEmpty() {
        return members.isEmpty();
    }

    /** @return Copies of all members, in no particular order. */
    public List<byte[]> toList() {
        return new ArrayList<>(members);
    }

    /** @return Up to {@code count} distinct random members (not removed). */
    public List<byte[]> randomDistinct(int count) {
        int n = members.size();
        if (count >= n) {
            return toList();
        }
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        List<byte[]> out = new ArrayList<>(count);
        if (count * 4 < n) {
            // Few members: sample positions until enough distinct ones are found
            java.util.HashSet<Integer> picked = new java.util.HashSet<>();
            while (out.size() < count) {
                int p = rnd.nextInt(n);
                if (picked.add(p)) out.add(members.get(p));
            }
            return out;
        }
        List<byte[]> all = toList();
        for (int i = 0; i < count; i++) {
            int j = i + rnd.nextInt(n - i);
            byte[] tmp = all.get(i);
            all.set(i, all.get(j));
            all.set(j, tmp);
            out.add(all.get(i));
        }
        return out;
    }

    /** Removes and returns up to {@code count} random members. */
    public List<byte[]> pop(int count) {
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        int k = Math.min(count, members.size());
        List<byte[]> out = new ArrayList<>(k);
        for (int i = 0; i < k; i++) {
            int p = rnd.nextInt(members.size());
            positions.remove(ByteBuffer.wrap(members.get(p)));
            out.add(removeAt(p));
        }
        return out;
    }

    public Iterator<byte[]> iterator() {
        return toList().iterator();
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
}
