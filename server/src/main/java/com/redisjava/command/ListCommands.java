package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisList;
import com.redisjava.datastruct.RedisObject;

import java.util.Map;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.error;

/** LINDEX, LSET, LREM, LTRIM, LPUSHX, RPUSHX. */
final class ListCommands {

    private ListCommands() {
    }

    static void register(Map<String, Command> m) {
        m.put("LINDEX", Cmd.read((c, a) -> {
            Long index = IncrCommand.parseStrictLong(arg(a, 2));
            if (index == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o == null) {
                c.writeNullBulkString();
            } else if (!o.isList()) {
                c.write(Responses.WRONG_TYPE_ERROR);
            } else {
                c.writeBulkString(o.asList().index(index));
            }
        }));

        m.put("LSET", Cmd.grow((c, a) -> {
            Long index = IncrCommand.parseStrictLong(arg(a, 2));
            if (index == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o == null) {
                error(c, "ERR no such key");
            } else if (!o.isList()) {
                c.write(Responses.WRONG_TYPE_ERROR);
            } else if (!o.asList().set(index, arg(a, 3))) {
                error(c, "ERR index out of range");
            } else {
                c.write(Responses.OK);
            }
        }));

        m.put("LREM", Cmd.write((c, a) -> {
            Long count = IncrCommand.parseStrictLong(arg(a, 2));
            if (count == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            Db db = Db.getInstance();
            RedisObject o = db.getObject(arg(a, 1));
            if (o == null) {
                c.writeInteger(0);
                return;
            }
            if (!o.isList()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            RedisList list = o.asList();
            long removed = list.remove(count, arg(a, 3));
            if (list.isEmpty()) db.del(arg(a, 1));
            c.writeInteger(removed);
        }));

        m.put("LTRIM", Cmd.write((c, a) -> {
            Long start = IncrCommand.parseStrictLong(arg(a, 2));
            Long stop = IncrCommand.parseStrictLong(arg(a, 3));
            if (start == null || stop == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            Db db = Db.getInstance();
            RedisObject o = db.getObject(arg(a, 1));
            if (o != null && !o.isList()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            if (o != null) {
                RedisList list = o.asList();
                list.trim(start, stop);
                if (list.isEmpty()) db.del(arg(a, 1));
            }
            c.write(Responses.OK);
        }));

        m.put("LPUSHX", pushx(true));
        m.put("RPUSHX", pushx(false));
    }

    private static Command pushx(boolean left) {
        return Cmd.grow((c, a) -> {
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o == null) {
                c.writeInteger(0);
                return;
            }
            if (!o.isList()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            RedisList list = o.asList();
            long len = list.llen();
            for (int i = 2; i < a.length; i++) {
                len = left ? list.lpush(arg(a, i)) : list.rpush(arg(a, i));
            }
            c.writeInteger(len);
        });
    }
}
