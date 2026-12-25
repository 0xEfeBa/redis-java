package com.redisjava.command;

import com.redisjava.datastruct.BloomFilter;
import com.redisjava.datastruct.Db;
import com.redisjava.datastruct.HyperLogLog;
import com.redisjava.datastruct.RedisObject;
import com.redisjava.persistence.AofManager;

import java.util.Map;

import static com.redisjava.command.Cmd.arg;
import static com.redisjava.command.Cmd.bytes;
import static com.redisjava.command.Cmd.error;
import static com.redisjava.command.Cmd.is;

/** BGREWRITEAOF, and JREDIS.RESTORE, which a rewritten AOF uses for Bloom filters and HyperLogLogs. */
final class PersistenceCommands {

    private PersistenceCommands() {
    }

    static void register(Map<String, Command> m) {
        // Runs at the end of this event-loop round (after this round's writes reach
        // the file); Redis forks for this, here the rewrite blocks while it runs.
        m.put("BGREWRITEAOF", Cmd.read((c, a) -> {
            AofManager aof = AofManager.getInstance();
            if (aof == null || !aof.isEnabled()) {
                error(c, "ERR AOF is turned off (appendonly no)");
                return;
            }
            aof.requestRewrite();
            c.write(bytes("+Background append only file rewriting started\r\n"));
        }));

        m.put("JREDIS.RESTORE", Cmd.grow((c, a) -> {
            Db db = Db.getInstance();
            RedisObject value;
            if (is(a, 2, "BLOOM")) {
                BloomFilter bf = BloomFilter.restore(arg(a, 3));
                value = bf == null ? null : RedisObject.bloom(bf, db.getMemoryManager());
            } else if (is(a, 2, "HLL")) {
                HyperLogLog hll = HyperLogLog.restore(arg(a, 3));
                value = hll == null ? null : RedisObject.hll(hll, db.getMemoryManager());
            } else {
                c.write(Responses.ERR_SYNTAX);
                return;
            }
            if (value == null) {
                error(c, "ERR invalid payload");
                return;
            }
            db.set(arg(a, 1), value);
            c.write(Responses.OK);
        }));
    }
}
