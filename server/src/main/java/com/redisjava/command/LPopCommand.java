package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisList;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * LPOP key
 * <p>
 * Removes and returns the first element of the list stored at key.
 * Returns a bulk string, or null bulk string when key doesn't exist / list is empty.
 * </p>
 */
public class LPopCommand implements Command {

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public void execute(Connection conn, RespToken[] args) {
        // LPOP key [count]
        if (args.length != 2 && args.length != 3) {
            conn.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        long count = -1; // -1: no count given, reply with a single element
        if (args.length == 3) {
            Long parsed = IncrCommand.parseStrictLong(args[2].getData());
            if (parsed == null || parsed < 0) {
                conn.writeError("ERR value is out of range, must be positive");
                return;
            }
            count = parsed;
        }

        Db db = Db.getInstance();
        byte[] key = args[1].getData();
        RedisObject obj = db.getObject(key);

        if (obj == null) {
            if (count < 0) {
                conn.writeNullBulkString();
            } else {
                conn.write(NULL_ARRAY);
            }
            return;
        }
        if (!obj.isList()) {
            conn.write(Responses.WRONG_TYPE_ERROR);
            return;
        }

        RedisList list = obj.asList();
        if (count < 0) {
            conn.writeBulkString(list.lpop());
        } else {
            int n = (int) Math.min(count, list.llen());
            conn.writeArrayStart(n);
            for (int i = 0; i < n; i++) {
                conn.writeBulkString(list.lpop());
            }
        }

        // Remove key if list is now empty (Redis semantics)
        if (list.isEmpty()) {
            db.del(key);
        }
    }

    private static final byte[] NULL_ARRAY = "*-1\r\n".getBytes();
}
