package com.redisjava.protocol;

import com.redisjava.memory.EvictionManager;

import com.redisjava.command.Command;
import com.redisjava.command.CommandArity;
import com.redisjava.command.CommandRegistry;
import com.redisjava.command.Responses;
import com.redisjava.datastruct.Db;
import com.redisjava.network.Connection;
import com.redisjava.network.ProtocolHandler;

import java.nio.ByteBuffer;
import java.util.WeakHashMap;

import com.redisjava.persistence.AofManager;
import com.redisjava.persistence.TtlReaper;
import com.redisjava.stats.ServerStats;

/**
 * Redis protocol handler - bridges network layer with RESP parsing.
 * <p>
 * Implements {@link ProtocolHandler} to receive raw bytes from
 * the network layer, parse them into Redis commands, and dispatch
 * to the appropriate command handler.
 * </p>
 * <p>
 * Each connection gets its own RespParser to handle partial reads correctly.
 * </p>
 */
public class RedisProtocolHandler implements ProtocolHandler {

    /**
     * Per-connection parser map.
     * WeakHashMap ensures automatic cleanup when Connection is garbage collected.
     */
    private final WeakHashMap<Connection, RespParser> parsers = new WeakHashMap<>();
    private final CommandRegistry commandRegistry = new CommandRegistry();

    /**
     * Gets or creates a parser for the given connection.
     *
     * @param connection The connection.
     * @return Parser instance for this connection.
     */
    private RespParser getParser(Connection connection) {
        RespParser parser = parsers.get(connection);
        if (parser == null) {
            parser = new RespParser();
            parsers.put(connection, parser);
        }
        return parser;
    }

    /**
     * Handles incoming data from a connection.
     * <p>
     * Parses RESP data and dispatches complete commands.
     * </p>
     *
     * @param connection The connection that received data.
     * @param buffer     The read buffer containing incoming data.
     */
    @Override
    public void handle(Connection connection, ByteBuffer buffer) {
        try {
            RespParser parser = getParser(connection);
            RespToken token = parser.parse(buffer);

            if (token == null) {
                return; // Incomplete frame — wait for more data
            }

            // Pipelining: accumulate all responses for this read into one flush.
            // beginBatch() defers OP_WRITE registration; endBatch() registers it once.
            connection.beginBatch();
            try {
                while (token != null) {
                    processCommand(connection, token);
                    if (connection.isCloseAfterReply()) {
                        buffer.position(buffer.limit()); // QUIT: ignore what follows
                        break;
                    }
                    token = parser.parse(buffer);
                }
            } finally {
                connection.endBatch();
            }
        } catch (RuntimeException e) {
            // Protocol error or malformed input; protect the event loop.
            try {
                connection.write(Responses.ERR_SYNTAX);
            } catch (Exception ignored) {
            }
            connection.close();
        }
    }

    /** Connections that ran a write command in this event-loop round. */
    private final java.util.List<Connection> writersThisRound = new java.util.ArrayList<>();

    /**
     * Processes a parsed command by dispatching to the command registry.
     *
     * @param connection The connection to respond to.
     * @param command    The parsed command token (should be an array).
     */
    private void processCommand(Connection connection, RespToken command) {
        // Commands are RESP arrays: *N\r\n$len\r\nCMD\r\n...
        if (command.getType() != RespToken.Type.ARRAY || command.getArrayLength() == 0) {
            connection.write(Responses.ERR_SYNTAX);
            return;
        }

        RespToken[] args = command.getArrayElements();
        RespToken cmdToken = args[0];

        if (cmdToken.getType() != RespToken.Type.BULK_STRING) {
            connection.write(Responses.ERR_SYNTAX);
            return;
        }

        byte[] cmdName = cmdToken.getData();
        Command cmd = commandRegistry.lookup(cmdName, 0, cmdName.length);

        if (cmd == null) {
            byte[][] raw = new byte[args.length][];
            for (int i = 0; i < args.length; i++) {
                raw[i] = args[i].getData();
            }
            connection.write(CommandArity.unknownCommand(raw));
            return;
        }

        byte[] arityError = CommandArity.check(cmdName, args.length);
        if (arityError != null) {
            connection.write(arityError);
            return;
        }

        ServerStats.getInstance().commandExecuted();

        // Like Redis: while the AOF cannot be written, writes are refused so that
        // no client is told "OK" for data that would be lost
        AofManager aofState = AofManager.getInstance();
        if (cmd.isWrite() && aofState != null && aofState.isEnabled() && aofState.getWriteError() != null) {
            connection.writeError("MISCONF Errors writing to the AOF file: " + aofState.getWriteError());
            return;
        }

        // Like Redis: commands that may grow memory are checked (and keys evicted)
        // before they run, so no command is ever cut off half way
        if (cmd.denyOom()) {
            EvictionManager evictionManager = EvictionManager.getInstance();
            if (evictionManager != null && !evictionManager.ensureMemory()) {
                connection.write(Responses.ERR_OOM);
                return;
            }
        }

        cmd.execute(connection, args);

        if (cmd.isWrite()) {
            AofManager aof = AofManager.getInstance();
            if (aof != null && aof.isEnabled()) {
                if (!cmd.propagatesItself()) {
                    aof.append(args);
                }
                writersThisRound.add(connection);
            }
        }
    }

    @Override
    public void onConnect(Connection connection) {
        ServerStats.getInstance().connectionOpened();
        // Parser will be created lazily on first data
    }

    @Override
    public void onDisconnect(Connection connection) {
        ServerStats.getInstance().connectionClosed();
        // Explicit cleanup (WeakHashMap will also handle this automatically)
        parsers.remove(connection);
    }

    @Override
    public void beforeSleep() {
        // Write this iteration's commands to the AOF before replies go out
        AofManager aof = AofManager.getInstance();
        if (aof != null) {
            aof.beforeSleep();
            if (aof.takeFatalWriteError()) {
                // appendfsync always and the write failed: Redis exits here. We drop the
                // clients whose writes are not on disk instead, so none of them reads "OK".
                for (Connection c : writersThisRound) {
                    if (!c.isClosed()) {
                        onDisconnect(c);
                        c.close();
                    }
                }
            }
        }
        writersThisRound.clear();
    }

    @Override
    public void onCron(long now) {
        // Delegate to the adaptive TTL reaper (handles its own DB null-check)
        TtlReaper.getInstance().runCycle(now);
    }
}
