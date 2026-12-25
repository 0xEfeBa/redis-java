package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.datastruct.SkipList;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;
import com.redisjava.protocol.SafeEncoder;

import java.nio.charset.StandardCharsets;

/**
 * ZRANGEBYSCORE key min max [LIMIT offset count]
 *
 * min/max özel değerler:
 *   -inf  → Double.NEGATIVE_INFINITY
 *   +inf  → Double.POSITIVE_INFINITY
 *
 * Dönüş: üye listesi (member'lar, score yok)
 *
 * Örnekler:
 *   ZRANGEBYSCORE waitQueue -inf +inf            → tüm üyeler
 *   ZRANGEBYSCORE waitQueue -inf +inf LIMIT 0 10 → ilk 10
 *   ZRANGEBYSCORE waitQueue 1000 2000            → score aralığı
 */
public class ZRangeByScoreCommand implements Command {

    private static final byte[] OPT_LIMIT = "LIMIT".getBytes();
    private static final byte[] OPT_WITHSCORES = "WITHSCORES".getBytes();

    @Override
    public void execute(Connection conn, RespToken[] args) {
        // ZRANGEBYSCORE key min max [LIMIT offset count]
        if (args.length < 4) {
            conn.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        byte[] key = args[1].getData();
        Double minBound = ZScores.parseBound(args[2].getData(), true);
        Double maxBound = ZScores.parseBound(args[3].getData(), false);
        if (minBound == null || maxBound == null) {
            conn.write(ZScores.ERR_MIN_MAX);
            return;
        }
        double min = minBound;
        double max = maxBound;

        // [WITHSCORES] [LIMIT offset count], in any order
        long offset = 0;
        long count  = -1; // -1 = hepsi
        boolean withScores = false;

        for (int i = 4; i < args.length; i++) {
            byte[] opt = args[i].getData();
            if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_WITHSCORES)) {
                withScores = true;
            } else if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_LIMIT) && i + 2 < args.length) {
                Long o = IncrCommand.parseStrictLong(args[i + 1].getData());
                Long c = IncrCommand.parseStrictLong(args[i + 2].getData());
                if (o == null || c == null) {
                    conn.write(Responses.ERR_NOT_INTEGER);
                    return;
                }
                offset = o;
                count = c < 0 ? -1 : c;
                i += 2;
            } else {
                conn.write(Responses.ERR_SYNTAX);
                return;
            }
        }
        if (offset < 0) {
            conn.write(Responses.EMPTY_ARRAY);
            return;
        }

        Db db = Db.getInstance();
        RedisObject obj = db.getObject(key);

        if (obj == null) {
            conn.write(Responses.EMPTY_ARRAY);
            return;
        }
        if (!obj.isZset()) {
            conn.write(Responses.WRONG_TYPE_ERROR);
            return;
        }

        SkipList.ZEntry[] entries = obj.asZset().zrangeByScore(min, max, offset, count);

        conn.writeArrayStart(withScores ? entries.length * 2 : entries.length);
        for (SkipList.ZEntry e : entries) {
            conn.writeBulkString(e.member);
            if (withScores) {
                conn.writeBulkString(ZScores.format(e.score).getBytes(StandardCharsets.UTF_8));
            }
        }
    }

}
