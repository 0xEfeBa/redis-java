package com.redisjava.command;

import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * HMSET key field value [field value ...] — like HSET, but replies OK.
 * Deprecated in Redis but still used by clients, e.g. Spring Data Redis's
 * {@code opsForHash().putAll}.
 */
public class HMSetCommand implements Command {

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
        if (HSetCommand.setFields(conn, args, "hmset") >= 0) {
            conn.write(Responses.OK);
        }
    }
}
