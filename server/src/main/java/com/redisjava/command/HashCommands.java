package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.Dict;
import com.redisjava.datastruct.RString;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

import java.util.Map;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;
import static com.redisjava.command.Cmd.stringValue;

/** HMGET, HKEYS, HVALS, HSETNX, HSTRLEN, HINCRBY, HINCRBYFLOAT. */
final class HashCommands {

    private HashCommands() {
    }

    /** The hash at args[1], null if missing; writes WRONGTYPE and returns null for other types. */
    private static Dict hash(Connection c, RespToken[] a, boolean[] wrongType) {
        RedisObject o = Db.getInstance().getObject(arg(a, 1));
        if (o == null) return null;
        if (!o.isHash()) {
            c.write(Responses.WRONG_TYPE_ERROR);
            wrongType[0] = true;
            return null;
        }
        return o.asHash();
    }

    /** The hash at args[1], created if missing; null (after WRONGTYPE) for other types. */
    private static Dict hashForWrite(Connection c, RespToken[] a) {
        Db db = Db.getInstance();
        RedisObject o = db.getObject(arg(a, 1));
        if (o == null) {
            o = RedisObject.hash(new Dict(db.getMemoryManager()));
            db.set(arg(a, 1), o);
        } else if (!o.isHash()) {
            c.write(Responses.WRONG_TYPE_ERROR);
            return null;
        }
        return o.asHash();
    }

    private static void putField(Dict h, byte[] field, byte[] value) {
        h.put(field, RedisObject.string(RString.fromBytes(value, h.getMemoryManager())));
    }

    static void register(Map<String, Command> m) {
        m.put("HMGET", Cmd.read((c, a) -> {
            boolean[] wrong = new boolean[1];
            Dict h = hash(c, a, wrong);
            if (wrong[0]) return;
            c.writeArrayStart(a.length - 2);
            for (int i = 2; i < a.length; i++) {
                RedisObject v = h == null ? null : h.get(arg(a, i));
                c.writeBulkString(v == null ? null : stringValue(v));
            }
        }));

        m.put("HKEYS", Cmd.read((c, a) -> listHash(c, a, true)));
        m.put("HVALS", Cmd.read((c, a) -> listHash(c, a, false)));

        m.put("HSTRLEN", Cmd.read((c, a) -> {
            boolean[] wrong = new boolean[1];
            Dict h = hash(c, a, wrong);
            if (wrong[0]) return;
            RedisObject v = h == null ? null : h.get(arg(a, 2));
            c.writeInteger(v == null ? 0 : stringValue(v).length);
        }));

        m.put("HSETNX", Cmd.grow((c, a) -> {
            Dict h = hashForWrite(c, a);
            if (h == null) return;
            if (h.get(arg(a, 2)) != null) {
                c.writeInteger(0);
                return;
            }
            putField(h, arg(a, 2), arg(a, 3));
            c.writeInteger(1);
        }));

        m.put("HINCRBY", Cmd.grow((c, a) -> {
            Long incr = IncrCommand.parseStrictLong(arg(a, 3));
            if (incr == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            Dict h = hashForWrite(c, a);
            if (h == null) return;
            RedisObject v = h.get(arg(a, 2));
            long current = 0;
            if (v != null) {
                Long parsed = IncrCommand.parseStrictLong(stringValue(v));
                if (parsed == null) {
                    removeIfEmpty(a, h);
                    error(c, "ERR hash value is not an integer");
                    return;
                }
                current = parsed;
            }
            long result;
            try {
                result = Math.addExact(current, incr);
            } catch (ArithmeticException e) {
                removeIfEmpty(a, h);
                error(c, "ERR increment or decrement would overflow");
                return;
            }
            putField(h, arg(a, 2), bytes(Long.toString(result)));
            c.writeInteger(result);
        }));

        m.put("HINCRBYFLOAT", Cmd.grow((c, a) -> {
            Double incr = Cmd.parseFloat(arg(a, 3));
            if (incr == null) {
                error(c, "ERR value is not a valid float");
                return;
            }
            Dict h = hashForWrite(c, a);
            if (h == null) return;
            RedisObject v = h.get(arg(a, 2));
            Double current = v == null ? Double.valueOf(0) : Cmd.parseFloat(stringValue(v));
            if (current == null) {
                removeIfEmpty(a, h);
                error(c, "ERR hash value is not a float");
                return;
            }
            double result = current + incr;
            if (Double.isNaN(result) || Double.isInfinite(result)) {
                removeIfEmpty(a, h);
                error(c, "ERR increment would produce NaN or Infinity");
                return;
            }
            byte[] out = bytes(Cmd.formatFloat(result));
            putField(h, arg(a, 2), out);
            c.writeBulkString(out);
        }));
    }

    /** Drops a hash that a failed command created, so no empty key is left behind. */
    private static void removeIfEmpty(RespToken[] a, Dict h) {
        if (h.size() == 0) {
            Db.getInstance().del(arg(a, 1));
        }
    }

    private static void listHash(Connection c, RespToken[] a, boolean keys) {
        boolean[] wrong = new boolean[1];
        Dict h = hash(c, a, wrong);
        if (wrong[0]) return;
        if (h == null) {
            c.writeArrayStart(0);
            return;
        }
        c.writeArrayStart(h.size());
        for (Dict.Entry e : h.entries()) {
            c.writeBulkString(keys ? e.getKey().getBytes() : stringValue(e.getValue()));
        }
    }
}
