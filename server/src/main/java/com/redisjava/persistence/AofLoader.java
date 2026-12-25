package com.redisjava.persistence;

import com.redisjava.command.Command;
import com.redisjava.command.CommandRegistry;
import com.redisjava.datastruct.Db;
import com.redisjava.network.Connection;
import com.redisjava.protocol.RespParser;
import com.redisjava.protocol.RespToken;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * AOF file loader for startup recovery.
 * <p>
 * Reads and replays commands from AOF file to restore database state.
 * </p>
 */
public class AofLoader {

    private static final System.Logger LOG = System.getLogger(AofLoader.class.getName());

    private static final int BUFFER_SIZE = 64 * 1024; // 64KB read buffer

    /**
     * Loads and replays commands from an AOF file.
     * <p>
     * If the file ends in the middle of a command (the server or OS crashed
     * while writing it), everything up to the last complete command is loaded
     * and the incomplete tail is cut off, like Redis with
     * {@code aof-load-truncated yes}. Otherwise new commands would be appended
     * after the partial one and corrupt the file.
     * </p>
     *
     * @param aofPath Path to the AOF file.
     * @param db      The database to restore (the {@link Db} singleton, which commands use).
     * @return Number of commands replayed.
     * @throws IllegalStateException if the file is corrupt before its end; it is left untouched.
     */
    public static int load(Path aofPath, Db db) {
        if (!Files.exists(aofPath)) {
            return 0;
        }

        int commandCount = 0;
        CommandRegistry registry = new CommandRegistry();
        RespParser parser = new RespParser();
        ByteBuffer buffer = ByteBuffer.allocate(BUFFER_SIZE);
        long bufferStart = 0;     // file offset of buffer[0]
        long lastCompleteEnd = 0; // file offset just past the last complete command
        long fileSize;

        // Replay as of the time the commands ran: no expiry, no maxmemory, no eviction
        db.setLoading(true);
        try (FileChannel channel = FileChannel.open(aofPath, StandardOpenOption.READ)) {
            fileSize = channel.size();
            while (true) {
                if (!buffer.hasRemaining()) {
                    throw new IllegalStateException("AOF " + aofPath
                            + " is corrupt: no command could be parsed after offset " + lastCompleteEnd);
                }
                int read = channel.read(buffer);
                buffer.flip();

                RespToken token;
                try {
                    while (true) {
                        // An AOF only holds RESP arrays: every command must start with '*'
                        // (the parser alone would also accept inline commands).
                        boolean atCommandStart = bufferStart + buffer.position() == lastCompleteEnd;
                        if (atCommandStart && buffer.hasRemaining() && buffer.get(buffer.position()) != '*') {
                            throw new IllegalStateException("AOF " + aofPath + " is corrupt at offset "
                                    + lastCompleteEnd + ": expected '*' at the start of a command");
                        }
                        token = parser.parse(buffer);
                        if (token == null) {
                            break;
                        }
                        lastCompleteEnd = bufferStart + buffer.position();
                        if (replayCommand(token, registry)) {
                            commandCount++;
                        }
                    }
                } catch (IllegalStateException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw new IllegalStateException("AOF " + aofPath + " is corrupt after offset "
                            + lastCompleteEnd + ": " + e.getMessage(), e);
                }

                bufferStart += buffer.position();
                buffer.compact();
                if (read == -1) {
                    break;
                }
            }
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "AOF load error: " + e.getMessage(), e);
            return commandCount;
        } finally {
            db.setLoading(false);
        }

        if (lastCompleteEnd < fileSize) {
            LOG.log(System.Logger.Level.WARNING, "AOF " + aofPath + " ends with an incomplete command; loaded "
                    + commandCount + " commands and truncated it from " + fileSize + " to "
                    + lastCompleteEnd + " bytes");
            truncate(aofPath, lastCompleteEnd);
        }

        return commandCount;
    }

    private static void truncate(Path aofPath, long size) {
        try (FileChannel channel = FileChannel.open(aofPath, StandardOpenOption.WRITE)) {
            channel.truncate(size);
            channel.force(true);
        } catch (IOException e) {
            throw new IllegalStateException("Could not truncate incomplete AOF " + aofPath, e);
        }
    }

    /**
     * Replays one command by running it like a client would, with replies
     * discarded. Every command the server logs is replayed this way, so the AOF
     * reproduces lists, hashes, sorted sets, counters and TTLs, not only strings.
     *
     * @param command  The parsed command.
     * @param registry The command table.
     * @return true if the command was replayed.
     * @throws IllegalStateException if the command is unknown.
     */
    private static boolean replayCommand(RespToken command, CommandRegistry registry) {
        if (command.getType() != RespToken.Type.ARRAY || command.getArrayLength() < 1) {
            return false;
        }

        RespToken[] args = command.getArrayElements();
        byte[] cmdName = args[0].getData();
        if (cmdName == null) {
            return false;
        }

        Command cmd = registry.lookup(cmdName, 0, cmdName.length);
        if (cmd == null) {
            throw new IllegalStateException("AOF contains unknown command: " + new String(cmdName));
        }
        cmd.execute(DiscardingConnection.INSTANCE, args);
        return true;
    }

    /** Connection that drops every reply; used while replaying the AOF. */
    private static final class DiscardingConnection extends Connection {
        static final DiscardingConnection INSTANCE = new DiscardingConnection();

        private DiscardingConnection() {
            super(null, null);
        }

        @Override
        public void write(byte[] data) {
            // replies to replayed commands are not needed
        }

        @Override
        public void writeFromAddress(long address, int length) {
            // replies to replayed commands are not needed
        }
    }
}
