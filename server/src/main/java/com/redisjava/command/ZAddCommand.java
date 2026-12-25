package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.datastruct.SkipList;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;
import com.redisjava.protocol.SafeEncoder;

/**
 * ZADD key [NX|XX] score member [score member …]
 *
 * NX — sadece member yoksa ekle (var olanı güncelleme)
 * XX — sadece member varsa güncelle (yeni ekleme)
 * (flag yoksa) — ekle ya da güncelle (Redis varsayılanı)
 *
 * Dönüş: eklenen (yeni) eleman sayısı
 */
public class ZAddCommand implements Command {

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public boolean denyOom() {
        return true;
    }

    private static final byte[] OPT_NX = "NX".getBytes();
    private static final byte[] OPT_XX = "XX".getBytes();

    @Override
    public void execute(Connection conn, RespToken[] args) {
        if (args.length < 4) {
            conn.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        Db db   = Db.getInstance();
        byte[] key = args[1].getData();

        // ── Flag tespiti (NX / XX) ─────────────────────────────────────────
        int startIdx = 2;  // score'ların başladığı index
        boolean nx = false;
        boolean xx = false;

        while (startIdx < args.length) {
            byte[] flag = args[startIdx].getData();
            if (SafeEncoder.equalsIgnoreCase(flag, 0, flag.length, OPT_NX)) {
                nx = true;
            } else if (SafeEncoder.equalsIgnoreCase(flag, 0, flag.length, OPT_XX)) {
                xx = true;
            } else {
                break;
            }
            startIdx++;
        }
        if (nx && xx) {
            conn.writeError("ERR XX and NX options at the same time are not compatible");
            return;
        }

        // score+member çiftleri için arg sayısı kontrolü
        int pairArgs = args.length - startIdx;
        if (pairArgs < 2 || pairArgs % 2 != 0) {
            conn.write(Responses.ERR_SYNTAX);
            return;
        }

        // ── Skorları önce doğrula (Redis: hata varsa hiçbir şey eklenmez) ──
        double[] scores = new double[pairArgs / 2];
        for (int i = startIdx, n = 0; i < args.length; i += 2, n++) {
            Double score = parseScore(args[i].getData());
            if (score == null) {
                conn.write(ERR_NOT_FLOAT);
                return;
            }
            scores[n] = score;
        }

        // ── ZSet al ya da oluştur ──────────────────────────────────────────
        RedisObject obj = db.getObject(key);
        boolean created = false;
        SkipList zset;

        if (obj == null) {
            if (xx) {
                // XX: key yoksa hiç ekleme
                conn.writeInteger(0);
                return;
            }
            zset = new SkipList(db.getMemoryManager());
            obj  = RedisObject.zset(zset);
            created = true;
        } else if (!obj.isZset()) {
            conn.write(Responses.WRONG_TYPE_ERROR);
            return;
        } else {
            zset = obj.asZset();
        }

        // ── Ekle / güncelle ────────────────────────────────────────────────
        int added = 0;
        for (int i = startIdx, n = 0; i < args.length; i += 2, n++) {
            double score = scores[n];
            byte[] member = args[i + 1].getData();

            if (nx) {
                added += zset.zaddNx(score, member);
            } else if (xx) {
                zset.zaddXx(score, member); // updates only: adds nothing
            } else {
                added += zset.zadd(score, member);
            }
        }

        // Store only a new, non-empty set: re-setting an existing key would drop its TTL
        if (created && zset.zcard() > 0) {
            db.set(key, obj);
        } else if (created) {
            obj.free(db.getMemoryManager());
        }
        conn.writeInteger(added);
    }

    private static final byte[] ERR_NOT_FLOAT = "-ERR value is not a valid float\r\n".getBytes();

    /** Parses a score like Redis: decimal numbers and inf/+inf/-inf; null if invalid or NaN. */
    static Double parseScore(byte[] data) {
        String s = new String(data).trim();
        if (s.equalsIgnoreCase("inf") || s.equalsIgnoreCase("+inf")) return Double.POSITIVE_INFINITY;
        if (s.equalsIgnoreCase("-inf")) return Double.NEGATIVE_INFINITY;
        if (s.isEmpty() || s.equalsIgnoreCase("nan") || s.toLowerCase().contains("infinity")) return null;
        try {
            double d = Double.parseDouble(s);
            return Double.isNaN(d) ? null : d;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
