package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * PEXPIREAT command implementation.
 *
 * PEXPIREAT key unix-time-milliseconds
 * Returns: 1 if the timeout was set (or the key deleted because the time is in
 * the past), 0 if the key does not exist.
 *
 * The time is absolute, so the command is logged to the AOF as is; EXPIRE is
 * also logged in this form.
 */
public class PExpireAtCommand implements Command {

    /** 1 for PEXPIREAT (milliseconds), 1000 for EXPIREAT (seconds). */
    private final long unitMs;

    public PExpireAtCommand() {
        this(1);
    }

    public PExpireAtCommand(long unitMs) {
        this.unitMs = unitMs;
    }

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public void execute(Connection connection, RespToken[] args) {
        if (args.length != 3) {
            connection.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        byte[] key = args[1].getBulkString();
        byte[] timeBytes = args[2].getBulkString();
        if (key == null || timeBytes == null) {
            connection.write(Responses.ERR_SYNTAX);
            return;
        }

        Long time = IncrCommand.parseStrictLong(timeBytes);
        if (time == null) {
            connection.write(Responses.ERR_NOT_INTEGER);
            return;
        }
        if (time > Long.MAX_VALUE / unitMs || time < Long.MIN_VALUE / unitMs) {
            connection.writeError("ERR invalid expire time in '"
                    + (unitMs == 1 ? "pexpireat" : "expireat") + "' command");
            return;
        }
        final long expireAtMs = time * unitMs;

        Db db = Db.getInstance();
        if (expireAtMs <= System.currentTimeMillis() && !db.isLoading()) {
            connection.writeInteger(db.del(key) ? 1 : 0);
            return;
        }
        connection.writeInteger(db.expireAt(key, expireAtMs) ? 1 : 0);
    }
}
