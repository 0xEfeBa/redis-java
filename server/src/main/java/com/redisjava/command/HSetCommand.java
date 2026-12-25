package com.redisjava.command;

import com.redisjava.datastruct.*;
import com.redisjava.memory.MemoryManager;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

public class HSetCommand implements Command {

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
        int newFields = setFields(conn, args, "hset");
        if (newFields >= 0) {
            conn.writeInteger(newFields);
        }
    }

    /**
     * Stores field/value pairs; shared by HSET and HMSET.
     *
     * @return number of new fields, or -1 if an error reply was written.
     */
    static int setFields(Connection conn, RespToken[] args, String name) {
        // HSET key field value [field value ...]
        // args[0]=HSET, args[1]=key, then pairs of field+value
        if (args.length < 4 || (args.length - 2) % 2 != 0) {
            conn.writeError("ERR wrong number of arguments for '" + name + "' command");
            return -1;
        }

        Db db = Db.getInstance();
        MemoryManager memoryManager = db.getMemoryManager();

        byte[] keyBytes = args[1].getBulkString();
        byte[] key = keyBytes; // plain bytes: an RString here would leak off-heap memory
        RedisObject obj = db.getObject(key);

        if (obj == null) {
            Dict hash = new Dict(memoryManager);
            obj = RedisObject.hash(hash);
            db.set(key, obj);
        } else if (!obj.isHash()) {
            conn.writeError("WRONGTYPE Operation against a key holding the wrong kind of value");
            return -1;
        }

        Dict hash = obj.asHash();
        int newFields = 0;

        for (int i = 2; i < args.length; i += 2) {
            byte[] fieldBytes = args[i].getBulkString();
            byte[] valueBytes = args[i + 1].getBulkString();

            RedisObject existing = hash.get(fieldBytes);
            if (existing == null) newFields++;

            RString valueStr = RString.fromBytes(valueBytes, memoryManager);
            hash.put(fieldBytes, RedisObject.string(valueStr));
        }

        return newFields;
    }
}
