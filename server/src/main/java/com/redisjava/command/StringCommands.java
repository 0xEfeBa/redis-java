package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;

import java.util.Map;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;
import static com.redisjava.command.Cmd.stringValue;

/** MGET, MSET, MSETNX, APPEND, STRLEN, GETSET, GETDEL, GETRANGE, SETEX, PSETEX, INCRBYFLOAT. */
final class StringCommands {

    private static final byte[] SET = bytes("SET");
    private static final byte[] PXAT = bytes("PXAT");

    private StringCommands() {
    }

    static void register(Map<String, Command> m) {
        m.put("MGET", Cmd.read((c, a) -> {
            Db db = Db.getInstance();
            c.writeArrayStart(a.length - 1);
            for (int i = 1; i < a.length; i++) {
                RedisObject o = db.getObject(arg(a, i));
                c.writeBulkString(o != null && o.isString() ? stringValue(o) : null);
            }
        }));

        m.put("MSET", Cmd.grow((c, a) -> {
            if (a.length % 2 == 0) {
                error(c, "ERR wrong number of arguments for 'mset' command");
                return;
            }
            Db db = Db.getInstance();
            for (int i = 1; i < a.length; i += 2) {
                db.set(arg(a, i), arg(a, i + 1));
            }
            c.write(Responses.OK);
        }));

        m.put("MSETNX", Cmd.grow((c, a) -> {
            if (a.length % 2 == 0) {
                error(c, "ERR wrong number of arguments for 'msetnx' command");
                return;
            }
            Db db = Db.getInstance();
            for (int i = 1; i < a.length; i += 2) {
                if (db.getObject(arg(a, i)) != null) {
                    c.writeInteger(0);
                    return;
                }
            }
            for (int i = 1; i < a.length; i += 2) {
                db.set(arg(a, i), arg(a, i + 1));
            }
            c.writeInteger(1);
        }));

        m.put("APPEND", Cmd.grow((c, a) -> {
            Db db = Db.getInstance();
            byte[] key = arg(a, 1);
            byte[] extra = arg(a, 2);
            RedisObject o = db.getObject(key);
            if (o == null) {
                db.set(key, extra);
                c.writeInteger(extra.length);
                return;
            }
            if (!o.isString()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            byte[] old = stringValue(o);
            byte[] joined = new byte[old.length + extra.length];
            System.arraycopy(old, 0, joined, 0, old.length);
            System.arraycopy(extra, 0, joined, old.length, extra.length);
            db.set(key, joined, db.expireAtMs(key));
            c.writeInteger(joined.length);
        }));

        m.put("STRLEN", Cmd.read((c, a) -> {
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o == null) {
                c.writeInteger(0);
            } else if (!o.isString()) {
                c.write(Responses.WRONG_TYPE_ERROR);
            } else {
                c.writeInteger(stringValue(o).length);
            }
        }));

        m.put("GETSET", Cmd.grow((c, a) -> {
            Db db = Db.getInstance();
            byte[] key = arg(a, 1);
            RedisObject o = db.getObject(key);
            if (o != null && !o.isString()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            byte[] old = o == null ? null : stringValue(o);
            db.set(key, arg(a, 2));
            c.writeBulkString(old);
        }));

        m.put("GETDEL", Cmd.write((c, a) -> {
            Db db = Db.getInstance();
            byte[] key = arg(a, 1);
            RedisObject o = db.getObject(key);
            if (o == null) {
                c.writeNullBulkString();
            } else if (!o.isString()) {
                c.write(Responses.WRONG_TYPE_ERROR);
            } else {
                byte[] value = stringValue(o);
                db.del(key);
                c.writeBulkString(value);
            }
        }));

        m.put("GETRANGE", Cmd.read((c, a) -> {
            Long start = IncrCommand.parseStrictLong(arg(a, 2));
            Long end = IncrCommand.parseStrictLong(arg(a, 3));
            if (start == null || end == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o != null && !o.isString()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            byte[] v = o == null ? new byte[0] : stringValue(o);
            long len = v.length;
            long s = start, e = end;
            if (s < 0 && e < 0 && s > e) {
                c.writeBulkString(new byte[0]);
                return;
            }
            if (s < 0) s = len + s;
            if (e < 0) e = len + e;
            if (s < 0) s = 0;
            if (e < 0) e = 0;
            if (e >= len) e = len - 1;
            if (s > e || len == 0) {
                c.writeBulkString(new byte[0]);
                return;
            }
            c.writeBulkString(java.util.Arrays.copyOfRange(v, (int) s, (int) e + 1));
        }));

        m.put("SETEX", setex("setex", 1000));
        m.put("PSETEX", setex("psetex", 1));

        m.put("INCRBYFLOAT", Cmd.grow((c, a) -> {
            Db db = Db.getInstance();
            byte[] key = arg(a, 1);
            RedisObject o = db.getObject(key);
            if (o != null && !o.isString()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            Double current = o == null ? Double.valueOf(0) : Cmd.parseFloat(stringValue(o));
            Double incr = Cmd.parseFloat(arg(a, 2));
            if (current == null || incr == null) {
                error(c, "ERR value is not a valid float");
                return;
            }
            double result = current + incr;
            if (Double.isNaN(result) || Double.isInfinite(result)) {
                error(c, "ERR increment would produce NaN or Infinity");
                return;
            }
            byte[] out = bytes(Cmd.formatFloat(result));
            db.set(key, out, o == null ? 0 : db.expireAtMs(key));
            c.writeBulkString(out);
        }));
    }

    private static Command setex(String name, long unitMs) {
        return Cmd.growSelf((c, a) -> {
            Long amount = IncrCommand.parseStrictLong(arg(a, 2));
            if (amount == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            long now = System.currentTimeMillis();
            if (amount <= 0 || amount > (Long.MAX_VALUE - now) / unitMs) {
                error(c, "ERR invalid expire time in '" + name + "' command");
                return;
            }
            long expireAtMs = now + amount * unitMs;
            byte[] key = arg(a, 1);
            byte[] value = arg(a, 3);
            Db.getInstance().set(key, value, expireAtMs);
            Cmd.propagate(SET, key, value, PXAT, bytes(Long.toString(expireAtMs)));
            c.write(Responses.OK);
        });
    }
}
