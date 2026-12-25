package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.datastruct.SkipList;

import java.util.Map;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;
import static com.redisjava.command.Cmd.is;

/** ZINCRBY, ZREVRANGE, ZREVRANK. */
final class ZSetCommands {

    private ZSetCommands() {
    }

    static void register(Map<String, Command> m) {
        m.put("ZINCRBY", Cmd.grow((c, a) -> {
            Double incr = ZAddCommand.parseScore(arg(a, 2));
            if (incr == null) {
                error(c, "ERR value is not a valid float");
                return;
            }
            Db db = Db.getInstance();
            byte[] key = arg(a, 1);
            byte[] member = arg(a, 3);
            RedisObject o = db.getObject(key);
            if (o != null && !o.isZset()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            SkipList zset = o == null ? null : o.asZset();
            double current = zset == null ? Double.NaN : zset.zscore(member);
            double result = Double.isNaN(current) ? incr : current + incr;
            if (Double.isNaN(result)) {
                error(c, "ERR resulting score is not a number (NaN)");
                return;
            }
            if (zset == null) {
                zset = new SkipList(db.getMemoryManager());
                db.set(key, RedisObject.zset(zset));
            }
            zset.zadd(result, member);
            c.writeBulkString(bytes(ZScores.format(result)));
        }));

        m.put("ZREVRANGE", Cmd.read((c, a) -> {
            Long start = IncrCommand.parseStrictLong(arg(a, 2));
            Long stop = IncrCommand.parseStrictLong(arg(a, 3));
            if (start == null || stop == null) {
                c.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            boolean withScores = false;
            if (a.length == 5 && is(a, 4, "WITHSCORES")) {
                withScores = true;
            } else if (a.length != 4) {
                c.write(Responses.ERR_SYNTAX);
                return;
            }
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o == null) {
                c.writeArrayStart(0);
                return;
            }
            if (!o.isZset()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            SkipList zset = o.asZset();
            long size = zset.zcard();
            long s = start < 0 ? Math.max(0, size + start) : start;
            long e = stop < 0 ? size + stop : Math.min(stop, size - 1);
            if (s >= size || e < 0 || s > e) {
                c.writeArrayStart(0);
                return;
            }
            SkipList.ZEntry[] asc = zset.zrange(size - 1 - e, size - 1 - s);
            c.writeArrayStart(withScores ? asc.length * 2 : asc.length);
            for (int i = asc.length - 1; i >= 0; i--) {
                c.writeBulkString(asc[i].member);
                if (withScores) c.writeBulkString(bytes(ZScores.format(asc[i].score)));
            }
        }));

        m.put("ZREVRANK", Cmd.read((c, a) -> {
            if (a.length > 3) {
                c.write(Responses.ERR_SYNTAX);
                return;
            }
            RedisObject o = Db.getInstance().getObject(arg(a, 1));
            if (o == null) {
                c.writeNullBulkString();
                return;
            }
            if (!o.isZset()) {
                c.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            long rank = o.asZset().zrank(arg(a, 2));
            if (rank < 0) {
                c.writeNullBulkString();
            } else {
                c.writeInteger(o.asZset().zcard() - 1 - rank);
            }
        }));
    }
}
