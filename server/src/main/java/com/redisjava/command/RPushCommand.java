package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.RedisList;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * RPUSH key value [value …]
 * <p>
 * Appends one or more values to the tail of a list.
 * If the key does not exist, a new list is created.
 * Returns the list length after the operation.
 * </p>
 */
public class RPushCommand implements Command {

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
        if (args.length < 3) {
            conn.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        Db db = Db.getInstance();
        byte[] key = args[1].getData();

        RedisObject obj = db.getObject(key);
        RedisList list;

        if (obj == null) {
            list = new RedisList(db.getMemoryManager());
            obj = RedisObject.list(list);
            db.set(key, obj); // only when created: re-setting would drop the key's TTL
        } else if (!obj.isList()) {
            conn.write(Responses.WRONG_TYPE_ERROR);
            return;
        } else {
            list = obj.asList();
        }

        for (int i = 2; i < args.length; i++) {
            list.rpush(args[i].getData());
        }

        conn.writeInteger(list.llen());
    }
}
