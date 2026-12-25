package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bulkArray;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;
import static com.redisjava.command.Cmd.is;
import static com.redisjava.command.Cmd.str;

/** KEYS, SCAN, TYPE, RENAME, RENAMENX, DBSIZE, RANDOMKEY, UNLINK, EXPIREAT, FLUSHDB, SELECT. */
final class KeyCommands {

    private KeyCommands() {
    }

    static void register(Map<String, Command> m, Command del, Command flushAll) {
        m.put("KEYS", Cmd.read((c, a) -> {
            byte[] pattern = arg(a, 1);
            List<byte[]> out = new ArrayList<>();
            for (byte[] key : Db.getInstance().keys()) {
                if (Glob.matches(pattern, key)) out.add(key);
            }
            bulkArray(c, out);
        }));

        // SCAN returns everything in one step: COUNT is only a hint in Redis too,
        // and returning all keys with cursor 0 keeps the "every key that exists
        // for the whole scan is returned" guarantee without a stable cursor.
        m.put("SCAN", Cmd.read((c, a) -> {
            Long cursor = IncrCommand.parseStrictLong(arg(a, 1));
            if (cursor == null || cursor < 0) {
                error(c, "ERR invalid cursor");
                return;
            }
            byte[] pattern = null;
            String type = null;
            for (int i = 2; i < a.length; i++) {
                if (i + 1 >= a.length) {
                    c.write(Responses.ERR_SYNTAX);
                    return;
                }
                if (is(a, i, "MATCH")) {
                    pattern = arg(a, ++i);
                } else if (is(a, i, "COUNT")) {
                    Long count = IncrCommand.parseStrictLong(arg(a, ++i));
                    if (count == null) {
                        c.write(Responses.ERR_NOT_INTEGER);
                        return;
                    }
                    if (count < 1) {
                        c.write(Responses.ERR_SYNTAX);
                        return;
                    }
                } else if (is(a, i, "TYPE")) {
                    type = str(a, ++i);
                } else {
                    c.write(Responses.ERR_SYNTAX);
                    return;
                }
            }
            Db db = Db.getInstance();
            List<byte[]> out = new ArrayList<>();
            if (cursor == 0) {
                for (byte[] key : db.keys()) {
                    if (pattern != null && !Glob.matches(pattern, key)) continue;
                    if (type != null) {
                        RedisObject o = db.getObject(key);
                        if (o == null || !o.typeName().equalsIgnoreCase(type)) continue;
                    }
                    out.add(key);
                }
            }
            c.writeArrayStart(2);
            c.writeBulkString(bytes("0"));
            bulkArray(c, out);
        }));

        m.put("TYPE", Cmd.read((c, a) -> {
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            c.write(bytes("+" + (o == null ? "none" : o.typeName()) + "\r\n"));
        }));

        m.put("RENAME", Cmd.write((c, a) -> {
            if (!Db.getInstance().rename(arg(a, 1), arg(a, 2))) {
                error(c, "ERR no such key");
                return;
            }
            c.write(Responses.OK);
        }));

        m.put("RENAMENX", Cmd.write((c, a) -> {
            Db db = Db.getInstance();
            if (db.getObject(arg(a, 1)) == null) {
                error(c, "ERR no such key");
                return;
            }
            if (db.getObject(arg(a, 2)) != null) {
                c.writeInteger(0);
                return;
            }
            db.rename(arg(a, 1), arg(a, 2));
            c.writeInteger(1);
        }));

        m.put("DBSIZE", Cmd.read((c, a) -> c.writeInteger(Db.getInstance().keys().size())));

        m.put("RANDOMKEY", Cmd.read((c, a) -> {
            List<byte[]> keys = Db.getInstance().keys();
            c.writeBulkString(keys.isEmpty() ? null
                    : keys.get(ThreadLocalRandom.current().nextInt(keys.size())));
        }));

        m.put("UNLINK", del);
        m.put("EXPIREAT", new PExpireAtCommand(1000));
        m.put("FLUSHDB", flushAll);

        m.put("SELECT", Cmd.read((c, a) -> {
            Long index = IncrCommand.parseStrictLong(arg(a, 1));
            if (index == null) {
                c.write(Responses.ERR_NOT_INTEGER);
            } else if (index != 0) {
                error(c, "ERR DB index is out of range");
            } else {
                c.write(Responses.OK);
            }
        }));
    }
}
