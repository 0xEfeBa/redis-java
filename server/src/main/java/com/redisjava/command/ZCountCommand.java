package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * ZCOUNT key min max
 *
 * Verilen score aralığındaki eleman sayısını döner.
 * Özel değerler: -inf, +inf
 *
 * Örnek:
 *   ZCOUNT leaderboard 1000 2000  → 1000-2000 arası kaç üye var
 *   ZCOUNT waitQueue -inf +inf    → toplam eleman sayısı (ZCARD ile aynı)
 */
public class ZCountCommand implements Command {

    @Override
    public void execute(Connection conn, RespToken[] args) {
        if (args.length != 4) {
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

        Db db = Db.getInstance();
        RedisObject obj = db.getObject(key);

        if (obj == null) {
            conn.writeInteger(0);
            return;
        }
        if (!obj.isZset()) {
            conn.write(Responses.WRONG_TYPE_ERROR);
            return;
        }

        long count = obj.asZset().zcount(min, max);
        conn.writeInteger(count);
    }

}
