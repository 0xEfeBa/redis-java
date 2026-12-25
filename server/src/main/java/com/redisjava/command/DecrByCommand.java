package com.redisjava.command;

import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

public class DecrByCommand implements Command {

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
        // DECRBY key decrement
        if (args.length != 3) {
            conn.writeError("ERR wrong number of arguments for 'decrby' command");
            return;
        }

        Long parsed = IncrCommand.parseStrictLong(args[2].getBulkString());
        if (parsed == null) {
            conn.writeError("ERR value is not an integer or out of range");
            return;
        }
        long decrement = parsed;
        if (decrement == Long.MIN_VALUE) {
            conn.writeError("ERR decrement would overflow");
            return;
        }

        IncrCommand.executeIncrBy(conn, args, -decrement);
    }
}
