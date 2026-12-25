package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * ZREMRANGEBYSCORE key min max
 *
 * Verilen score aralığındaki tüm üyeleri siler.
 * Dönüş: silinen eleman sayısı
 *
 * Örnek:
 *   ZREMRANGEBYSCORE waitQueue -inf 1700000000  → eski kayıtları temizle
 */
public class ZRemRangeByScoreCommand implements Command {

    @Override
    public boolean isWrite() {
        return true;
    }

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

        long removed = obj.asZset().zremrangeByScore(min, max);
        if (obj.asZset().zcard() == 0) {
            db.del(key); // Redis removes empty collections
        }
        conn.writeInteger(removed);
    }

}
