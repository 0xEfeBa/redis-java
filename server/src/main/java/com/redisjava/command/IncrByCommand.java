package com.redisjava.command;

import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

public class IncrByCommand implements Command {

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
        // INCRBY key increment
        if (args.length != 3) {
            conn.writeError("ERR wrong number of arguments for 'incrby' command");
            return;
        }

        Long parsed = IncrCommand.parseStrictLong(args[2].getBulkString());
        if (parsed == null) {
            conn.writeError("ERR value is not an integer or out of range");
            return;
        }
        long increment = parsed;

        IncrCommand.executeIncrBy(conn, args, increment);
    }
}
