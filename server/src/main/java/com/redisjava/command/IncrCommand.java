package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RString;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

public class IncrCommand implements Command {

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public boolean denyOom() {
        return true;
    }

    @Override
    public void execute(Connection conn, RespToken[] args) {
        // INCR key
        if (args.length != 2) {
            conn.writeError("ERR wrong number of arguments for 'incr' command");
            return;
        }

        executeIncrBy(conn, args, 1);
    }

    /**
     * Parses a 64-bit integer the way Redis does (string2ll): no sign "+", no
     * leading zeros, no spaces, no overflow.
     *
     * @return the value, or null if the bytes are not such an integer.
     */
    public static Long parseStrictLong(byte[] bytes) {
        if (bytes == null || bytes.length == 0 || bytes.length > 20) return null;
        int start = bytes[0] == '-' ? 1 : 0;
        if (start == bytes.length) return null;
        if (bytes[start] == '0' && (bytes.length - start > 1 || start == 1)) return null; // "007", "-0"
        for (int i = start; i < bytes.length; i++) {
            if (bytes[i] < '0' || bytes[i] > '9') return null;
        }
        try {
            return Long.parseLong(new String(bytes, java.nio.charset.StandardCharsets.US_ASCII));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Shared INCR/INCRBY/DECR/DECRBY logic. Keeps the key's TTL, like Redis.
     */
    public static void executeIncrBy(Connection conn, RespToken[] args, long increment) {
        Db db = Db.getInstance();
        byte[] key = args[1].getBulkString();
        RedisObject obj = db.getObject(key);

        long value = 0;
        if (obj != null) {
            if (!obj.isString()) {
                conn.write(Responses.WRONG_TYPE_ERROR);
                return;
            }
            Long current = parseStrictLong(((RString) obj.getValue()).getBytes());
            if (current == null) {
                conn.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            value = current;
        }

        try {
            value = Math.addExact(value, increment);
        } catch (ArithmeticException e) {
            conn.writeError("ERR increment or decrement would overflow");
            return;
        }

        db.set(key, String.valueOf(value).getBytes(), db.expireAtMs(key));
        conn.writeInteger(value);
    }
}
