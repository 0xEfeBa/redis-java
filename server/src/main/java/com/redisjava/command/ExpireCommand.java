package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.persistence.AofManager;
import com.redisjava.protocol.RespToken;
import com.redisjava.network.Connection;

/**
 * EXPIRE command implementation.
 *
 * EXPIRE key seconds
 * Returns: 1 if the timeout was set, 0 if key does not exist.
 *
 * Redis-like semantics: seconds <= 0 means delete the key immediately.
 * The AOF receives {@code PEXPIREAT key <absolute ms>} (or {@code DEL key}),
 * so replaying it does not restart the timeout.
 */
public class ExpireCommand implements Command {

    /** true for PEXPIRE (milliseconds), false for EXPIRE (seconds). */
    private final boolean millis;

    /** EXPIRE key seconds. */
    public ExpireCommand() {
        this(false);
    }

    /**
     * @param millis true for PEXPIRE, whose timeout is in milliseconds.
     */
    public ExpireCommand(boolean millis) {
        this.millis = millis;
    }

    private static final byte[] DEL = "DEL".getBytes();
    private static final byte[] PEXPIREAT = "PEXPIREAT".getBytes();

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public boolean propagatesItself() {
        return true;
    }

    @Override
    public void execute(Connection connection, RespToken[] args) {
        if (args.length != 3) {
            connection.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        byte[] key = args[1].getBulkString();
        byte[] secondsBytes = args[2].getBulkString();
        if (key == null || secondsBytes == null) {
            connection.write(Responses.ERR_SYNTAX);
            return;
        }

        Long parsed = IncrCommand.parseStrictLong(secondsBytes);
        if (parsed == null) {
            connection.write(Responses.ERR_NOT_INTEGER);
            return;
        }
        final long seconds = parsed; // milliseconds for PEXPIRE

        Db db = Db.getInstance();
        AofManager aof = AofManager.getInstance();
        boolean aofEnabled = aof != null && aof.isEnabled();

        // Redis behavior: <= 0 seconds => delete key immediately if it exists.
        if (seconds <= 0) {
            boolean deleted = db.del(key);
            if (deleted && aofEnabled) {
                aof.appendCommand(DEL, key);
            }
            connection.writeInteger(deleted ? 1 : 0);
            return;
        }

        long now = System.currentTimeMillis();
        long unit = millis ? 1L : 1000L;
        if (seconds > (Long.MAX_VALUE - now) / unit) {
            connection.write(("-ERR invalid expire time in '" + (millis ? "pexpire" : "expire")
                    + "' command\r\n").getBytes());
            return;
        }
        long expireAtMs = now + (seconds * unit);
        boolean set = db.expireAt(key, expireAtMs);
        if (set && aofEnabled) {
            aof.appendCommand(PEXPIREAT, key, Long.toString(expireAtMs).getBytes());
        }
        connection.writeInteger(set ? 1 : 0);
    }
}
