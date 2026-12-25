package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.datastruct.RedisSet;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bulkArray;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;

/**
 * Sets: SADD, SREM, SMEMBERS, SISMEMBER, SMISMEMBER, SCARD, SPOP, SRANDMEMBER,
 * SINTER, SUNION, SDIFF.
 */
final class SetCommands {

    private static final byte[] SREM = bytes("SREM");
    private static final String ERR_RANGE = "ERR value is out of range, must be positive";

    private SetCommands() {
    }

    /** Thrown internally when a key holds another type. */
    private static final class WrongType extends RuntimeException {
        WrongType() {
            super(null, null, false, false);
        }
    }

    /** The set at a key, or null if missing. */
    private static RedisSet get(byte[] key) {
        RedisObject o = Db.getInstance().getObject(key);
        if (o == null) return null;
        if (!o.isSet()) throw new WrongType();
        return o.asSet();
    }

    private static void run(Connection c, RespToken[] a, Cmd.Body body) {
        try {
            body.run(c, a);
        } catch (WrongType e) {
            c.write(Responses.WRONG_TYPE_ERROR);
        }
    }

    private static Cmd read(Cmd.Body body) {
        return Cmd.read((c, a) -> run(c, a, body));
    }

    static void register(Map<String, Command> m) {
        m.put("SADD", Cmd.grow((c, a) -> run(c, a, (c2, a2) -> {
            Db db = Db.getInstance();
            RedisSet set = get(arg(a, 1));
            if (set == null) {
                set = new RedisSet(db.getMemoryManager());
                db.set(arg(a, 1), RedisObject.set(set));
            }
            int added = 0;
            for (int i = 2; i < a.length; i++) {
                if (set.add(arg(a, i))) added++;
            }
            c.writeInteger(added);
        })));

        m.put("SREM", Cmd.write((c, a) -> run(c, a, (c2, a2) -> {
            RedisSet set = get(arg(a, 1));
            int removed = 0;
            if (set != null) {
                for (int i = 2; i < a.length; i++) {
                    if (set.remove(arg(a, i))) removed++;
                }
                if (set.isEmpty()) Db.getInstance().del(arg(a, 1));
            }
            c.writeInteger(removed);
        })));

        m.put("SMEMBERS", read((c, a) -> {
            RedisSet set = get(arg(a, 1));
            bulkArray(c, set == null ? List.of() : set.toList());
        }));

        m.put("SISMEMBER", read((c, a) -> {
            RedisSet set = get(arg(a, 1));
            c.writeInteger(set != null && set.contains(arg(a, 2)) ? 1 : 0);
        }));

        m.put("SMISMEMBER", read((c, a) -> {
            RedisSet set = get(arg(a, 1));
            c.writeArrayStart(a.length - 2);
            for (int i = 2; i < a.length; i++) {
                c.writeInteger(set != null && set.contains(arg(a, i)) ? 1 : 0);
            }
        }));

        m.put("SCARD", read((c, a) -> {
            RedisSet set = get(arg(a, 1));
            c.writeInteger(set == null ? 0 : set.size());
        }));

        // SPOP picks at random, so the AOF gets the SREM of what was picked
        m.put("SPOP", Cmd.writeSelf((c, a) -> run(c, a, (c2, a2) -> {
            if (a.length > 3) {
                c.write(Responses.ERR_SYNTAX);
                return;
            }
            Long count = null;
            if (a.length == 3) {
                count = IncrCommand.parseStrictLong(arg(a, 2));
                if (count == null || count < 0) {
                    error(c, ERR_RANGE);
                    return;
                }
            }
            RedisSet set = get(arg(a, 1));
            if (set == null) {
                if (count == null) c.writeNullBulkString(); else c.writeArrayStart(0);
                return;
            }
            List<byte[]> popped = set.pop(count == null ? 1 : (int) Math.min(count, Integer.MAX_VALUE));
            if (set.isEmpty()) Db.getInstance().del(arg(a, 1));
            if (!popped.isEmpty()) {
                byte[][] aof = new byte[popped.size() + 2][];
                aof[0] = SREM;
                aof[1] = arg(a, 1);
                for (int i = 0; i < popped.size(); i++) aof[i + 2] = popped.get(i);
                Cmd.propagate(aof);
            }
            if (count == null) {
                c.writeBulkString(popped.get(0));
            } else {
                bulkArray(c, popped);
            }
        })));

        m.put("SRANDMEMBER", read((c, a) -> {
            if (a.length > 3) {
                c.write(Responses.ERR_SYNTAX);
                return;
            }
            Long count = null;
            if (a.length == 3) {
                count = IncrCommand.parseStrictLong(arg(a, 2));
                if (count == null) {
                    c.write(Responses.ERR_NOT_INTEGER);
                    return;
                }
            }
            RedisSet set = get(arg(a, 1));
            if (count == null) {
                List<byte[]> one = set == null ? List.of() : set.randomDistinct(1);
                c.writeBulkString(one.isEmpty() ? null : one.get(0));
                return;
            }
            if (set == null || count == 0) {
                c.writeArrayStart(0);
                return;
            }
            if (count > 0) {
                bulkArray(c, set.randomDistinct((int) Math.min(count, Integer.MAX_VALUE)));
                return;
            }
            if (-count > 100_000_000L) {
                error(c, ERR_RANGE);
                return;
            }
            List<byte[]> all = set.toList();
            List<byte[]> out = new ArrayList<>((int) -count);
            ThreadLocalRandom rnd = ThreadLocalRandom.current();
            for (long i = 0; i < -count; i++) out.add(all.get(rnd.nextInt(all.size())));
            bulkArray(c, out);
        }));

        m.put("SINTER", read((c, a) -> bulkArray(c, combine(a, 'i'))));
        m.put("SUNION", read((c, a) -> bulkArray(c, combine(a, 'u'))));
        m.put("SDIFF", read((c, a) -> bulkArray(c, combine(a, 'd'))));
    }

    private static List<byte[]> combine(RespToken[] a, char op) {
        RedisSet[] sets = new RedisSet[a.length - 1];
        for (int i = 1; i < a.length; i++) sets[i - 1] = get(arg(a, i)); // type-check them all first
        RedisSet result = new RedisSet();
        if (op == 'u') {
            for (RedisSet s : sets) {
                if (s != null) for (byte[] m : s.toList()) result.add(m);
            }
            return result.toList();
        }
        if (sets[0] == null) return List.of();
        outer:
        for (byte[] m : sets[0].toList()) {
            for (int i = 1; i < sets.length; i++) {
                boolean in = sets[i] != null && sets[i].contains(m);
                if (op == 'i' ? !in : in) continue outer;
            }
            result.add(m);
        }
        return result.toList();
    }
}
