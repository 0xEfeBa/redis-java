package com.redisjava.command;

import com.redisjava.datastruct.*;
import com.redisjava.memory.MemoryManager;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

public class HDelCommand implements Command {

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public void execute(Connection conn, RespToken[] args) {
        if (args.length < 3) {
            conn.writeError("ERR wrong number of arguments for 'hdel' command");
            return;
        }

        Db db = Db.getInstance();
        byte[] key = args[1].getBulkString();
        RedisObject obj = db.getObject(key);

        if (obj == null) {
            conn.writeInteger(0);
            return;
        }
        if (!obj.isHash()) {
            conn.write(Responses.WRONG_TYPE_ERROR);
            return;
        }

        Dict hash = obj.asHash();
        int deleted = 0;

        for (int i = 2; i < args.length; i++) {
            byte[] fieldBytes = args[i].getBulkString();
            if (hash.remove(fieldBytes)) {
                deleted++;
            }
        }

        if (hash.size() == 0) {
            db.del(key); // Redis removes empty collections
        }
        conn.writeInteger(deleted);
    }
}
