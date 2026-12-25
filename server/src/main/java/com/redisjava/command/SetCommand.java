package com.redisjava.command;

import com.redisjava.datastruct.Db;
import com.redisjava.network.Connection;
import com.redisjava.persistence.AofManager;
import com.redisjava.protocol.RespToken;
import com.redisjava.protocol.SafeEncoder;

/**
 * SET command implementation.
 * <p>
 * Supports: SET key value [NX|XX] [EX seconds|PX milliseconds|EXAT unix-seconds|PXAT unix-ms]
 * Also handles SETNX alias (zero-allocation, case-insensitive match).
 * </p>
 * <p>
 * The AOF receives the effect, not the arguments: {@code SET key value} or
 * {@code SET key value PXAT <absolute ms>}, so a relative TTL is not restarted
 * when the AOF is replayed, and NX/XX are not re-evaluated.
 * </p>
 */
public class SetCommand implements Command {

    @Override
    public boolean isWrite() {
        return true;
    }

    @Override
    public boolean denyOom() {
        return true;
    }

    @Override
    public boolean propagatesItself() {
        return true;
    }

    // Pre-allocated byte arrays for zero-allocation option parsing
    private static final byte[] CMD_SET   = "SET".getBytes();
    private static final byte[] CMD_SETNX = "SETNX".getBytes();
    private static final byte[] OPT_NX    = "NX".getBytes();
    private static final byte[] OPT_XX    = "XX".getBytes();
    private static final byte[] OPT_EX    = "EX".getBytes();
    private static final byte[] OPT_PX    = "PX".getBytes();
    private static final byte[] OPT_EXAT  = "EXAT".getBytes();
    private static final byte[] OPT_PXAT  = "PXAT".getBytes();

    private static final byte[] ERR_INVALID_EXPIRE =
            "-ERR invalid expire time in 'set' command\r\n".getBytes();

    @Override
    public void execute(Connection connection, RespToken[] args) {
        if (args.length < 3) {
            connection.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        byte[] key = args[1].getData();
        byte[] value = args[2].getData();

        if (key == null || value == null) {
            connection.write(Responses.ERR_SYNTAX);
            return;
        }

        // Zero-allocation SETNX alias detection
        byte[] cmdBytes = args[0].getData();
        boolean isSetNxCommand = SafeEncoder.equalsIgnoreCase(
                cmdBytes, 0, cmdBytes.length, CMD_SETNX);
        if (isSetNxCommand && args.length != 3) {
            connection.write(Responses.ERR_WRONG_ARGS);
            return;
        }

        boolean nx = isSetNxCommand;
        boolean xx = false;
        boolean hasExpire = false;
        long expireAtMs = 0;
        long now = System.currentTimeMillis();

        for (int i = 3; i < args.length; i++) {
            byte[] opt = args[i].getData();
            if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_NX) && !xx) {
                nx = true;
                continue;
            }
            if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_XX) && !nx) {
                xx = true;
                continue;
            }

            int unitMs;
            boolean absolute;
            if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_EX)) {
                unitMs = 1000;
                absolute = false;
            } else if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_PX)) {
                unitMs = 1;
                absolute = false;
            } else if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_EXAT)) {
                unitMs = 1000;
                absolute = true;
            } else if (SafeEncoder.equalsIgnoreCase(opt, 0, opt.length, OPT_PXAT)) {
                unitMs = 1;
                absolute = true;
            } else {
                connection.write(Responses.ERR_SYNTAX);
                return;
            }

            if (hasExpire || i + 1 >= args.length) {
                connection.write(Responses.ERR_SYNTAX);
                return;
            }
            long amount;
            try {
                amount = Long.parseLong(new String(args[++i].getData()));
            } catch (NumberFormatException e) {
                connection.write(Responses.ERR_NOT_INTEGER);
                return;
            }
            if (amount <= 0 || amount > Long.MAX_VALUE / unitMs) {
                connection.write(ERR_INVALID_EXPIRE);
                return;
            }
            long ms = amount * unitMs;
            if (!absolute && ms > Long.MAX_VALUE - now) {
                connection.write(ERR_INVALID_EXPIRE);
                return;
            }
            expireAtMs = absolute ? ms : now + ms;
            hasExpire = true;
        }

        Db db = Db.getInstance();
        boolean exists = (db.getObject(key) != null);

        if ((nx && exists) || (xx && !exists)) {
            if (isSetNxCommand) {
                connection.writeInteger(0);
            } else {
                connection.write(Responses.NULL_BULK_STRING);
            }
            return;
        }

        db.set(key, value, expireAtMs);

        AofManager aof = AofManager.getInstance();
        if (aof != null && aof.isEnabled()) {
            if (hasExpire) {
                aof.appendCommand(CMD_SET, key, value, OPT_PXAT, Long.toString(expireAtMs).getBytes());
            } else {
                aof.appendCommand(CMD_SET, key, value);
            }
        }

        if (isSetNxCommand) {
            connection.writeInteger(1);
        } else {
            connection.write(Responses.OK);
        }
    }
}
