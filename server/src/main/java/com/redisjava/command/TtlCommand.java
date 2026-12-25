package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * TTL command implementation.
 *
 * TTL key
 * Returns:
 * -2 if the key does not exist
 * -1 if the key exists but has no associated expire
 * >= 0 TTL in seconds
 */
public class TtlCommand implements Command {

    /** true for PTTL (milliseconds), false for TTL (seconds). */
    private final boolean millis;

    /** TTL key. */
    public TtlCommand() {
        this(false);
    }

    /**
     * @param millis true for PTTL, which replies in milliseconds.
     */
    public TtlCommand(boolean millis) {
        this.millis = millis;
    }


    @Override
    public void execute(Connection connection, RespToken[] args) {
        if (args.length != 2) {
            connection.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        byte[] key = args[1].getBulkString();
        if (key == null) {
            connection.write(Responses.ERR_SYNTAX);
            return;
        }

        Db db = Db.getInstance();
        connection.writeInteger(millis ? db.ttlMs(key) : db.ttlSeconds(key));
    }
}

