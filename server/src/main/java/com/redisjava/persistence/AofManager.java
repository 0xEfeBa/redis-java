package com.redisjava.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import com.redisjava.protocol.RespToken;

/**
 * Append-Only File (AOF) persistence manager.
 * <p>
 * Logs all write commands to disk in RESP format.
 * On startup, replays the AOF to restore state.
 * </p>
 * <p>
 * Commands are collected in a buffer on the event loop thread and written to
 * the file by {@link #beforeSleep()} at the end of every event loop iteration,
 * before any reply is sent. {@link AofFsyncPolicy} decides when the file is
 * forced to disk.
 * </p>
 */
public class AofManager {

    private static final System.Logger LOG = System.getLogger(AofManager.class.getName());

    private static final int BUFFER_SIZE = 16 * 1024; // 16KB buffer

    /** Interval of the background fsync in {@link AofFsyncPolicy#EVERYSEC} mode. */
    private static final long FSYNC_INTERVAL_MS = 1000;

    private static AofManager instance;

    private final Path aofPath;
    private final AofFsyncPolicy fsyncPolicy;
    private final ByteBuffer buffer;
    private FileChannel channel;
    private boolean enabled;

    /** Set when bytes reached the file since the last fsync. */
    private volatile boolean dirty;
    private Thread fsyncThread;

    /**
     * Initializes the AOF manager with the default {@link AofFsyncPolicy#EVERYSEC} policy.
     *
     * @param aofPath Path to the AOF file.
     */
    public static void init(Path aofPath) {
        init(aofPath, AofFsyncPolicy.EVERYSEC);
    }

    /**
     * Initializes the AOF manager.
     *
     * @param aofPath     Path to the AOF file.
     * @param fsyncPolicy When to force the file to disk.
     */
    public static void init(Path aofPath, AofFsyncPolicy fsyncPolicy) {
        instance = new AofManager(aofPath, fsyncPolicy);
    }

    /**
     * Gets the singleton instance.
     *
     * @return The AOF manager, or null if not initialized.
     */
    public static AofManager getInstance() {
        return instance;
    }

    /**
     * Closes the current AOF (if any) and clears the singleton, so a later
     * server can start without AOF or with a different file.
     */
    public static void reset() {
        AofManager current = instance;
        instance = null;
        if (current != null) {
            current.close();
        }
    }

    private AofManager(Path aofPath, AofFsyncPolicy fsyncPolicy) {
        this.aofPath = aofPath;
        this.fsyncPolicy = fsyncPolicy;
        this.buffer = ByteBuffer.allocateDirect(BUFFER_SIZE);
        this.enabled = false;
    }

    /**
     * Opens the AOF file for writing.
     *
     * @throws IOException If the file cannot be opened.
     */
    public void open() throws IOException {
        this.channel = FileChannel.open(aofPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
        this.enabled = true;

        if (fsyncPolicy == AofFsyncPolicy.EVERYSEC) {
            fsyncThread = new Thread(this::fsyncLoop, "aof-fsync");
            fsyncThread.setDaemon(true);
            fsyncThread.start();
        }
    }

    /**
     * Writes buffered commands to the file; with {@link AofFsyncPolicy#ALWAYS}
     * also forces them to disk. Called by the event loop before it waits for
     * I/O, so a command is in the file before its reply is sent.
     */
    public void beforeSleep() {
        if (!enabled)
            return;

        flush();
        if (fsyncPolicy == AofFsyncPolicy.ALWAYS && dirty) {
            dirty = false;
            force();
        }
    }

    private void fsyncLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Thread.sleep(FSYNC_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            if (dirty) {
                // Clear first: a write landing during force() is synced next round
                dirty = false;
                force();
            }
        }
    }

    private void force() {
        FileChannel ch = channel;
        if (ch == null || !ch.isOpen())
            return;
        try {
            ch.force(false);
        } catch (java.nio.channels.ClosedChannelException e) {
            // Closed concurrently during shutdown; close() syncs on its own
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "AOF fsync error: " + e.getMessage(), e);
        }
    }

    private void stopFsyncThread() {
        Thread thread = fsyncThread;
        fsyncThread = null;
        if (thread == null)
            return;
        thread.interrupt();
        try {
            thread.join(2_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Appends a SET command to the AOF.
     *
     * @param key   The key bytes.
     * @param value The value bytes.
     */
    /**
     * Appends a generic command to the AOF.
     *
     * @param args The command arguments as RespTokens.
     */
    public void append(RespToken[] args) {
        if (!enabled)
            return;

        byte[][] parts = new byte[args.length][];
        for (int i = 0; i < args.length; i++) {
            byte[] data = args[i].getData();
            if (data == null) {
                // Commands always arrive as bulk strings; anything else would make the
                // array header disagree with the elements written and corrupt the file.
                throw new IllegalArgumentException("AOF arguments must be bulk strings, got "
                        + args[i].getType() + " at index " + i);
            }
            parts[i] = data;
        }
        appendCommand(parts);
    }

    /**
     * Appends a command given as raw arguments, e.g. {@code appendCommand(DEL, key)}.
     * Used for effects that are not the client's own command (evictions,
     * time-dependent commands rewritten to absolute times).
     *
     * @param args Command name followed by its arguments.
     */
    public void appendCommand(byte[]... args) {
        if (!enabled)
            return;

        appendArrayHeader(args.length);
        for (byte[] arg : args) {
            appendBulkString(arg);
        }
        flushIfNeeded();
    }

    /**
     * Appends a SET command to the AOF.
     * 
     * @deprecated Use append(RespToken[] args) instead.
     */
    public void appendSet(byte[] key, byte[] value) {
        if (!enabled)
            return;

        // *3\r\n$3\r\nSET\r\n$keylen\r\nkey\r\n$valuelen\r\nvalue\r\n
        appendArrayHeader(3);
        appendBulkString("SET".getBytes());
        appendBulkString(key);
        appendBulkString(value);
        flushIfNeeded();
    }

    /**
     * Appends a DEL command to the AOF.
     * 
     * @deprecated Use append(RespToken[] args) instead.
     */
    public void appendDel(byte[] key) {
        if (!enabled)
            return;

        // *2\r\n$3\r\nDEL\r\n$keylen\r\nkey\r\n
        appendArrayHeader(2);
        appendBulkString("DEL".getBytes());
        appendBulkString(key);
        flushIfNeeded();
    }

    /**
     * Writes RESP array header to buffer.
     */
    private void appendArrayHeader(int count) {
        ensureCapacity(16); // Max: *999999\r\n
        buffer.put((byte) '*');
        putNumber(count);
        buffer.put((byte) '\r');
        buffer.put((byte) '\n');
    }

    /**
     * Writes RESP bulk string to buffer.
     */
    private void appendBulkString(byte[] data) {
        // Header: $length\r\n (max ~12 bytes)
        int headerSize = 1 + numDigits(data.length) + 2;
        ensureCapacity(headerSize);
        buffer.put((byte) '$');
        putNumber(data.length);
        buffer.put((byte) '\r');
        buffer.put((byte) '\n');

        // Data + trailing CRLF
        if (data.length + 2 <= buffer.remaining()) {
            // Fits in buffer
            buffer.put(data);
            buffer.put((byte) '\r');
            buffer.put((byte) '\n');
        } else {
            // Too large for buffer - flush and write directly
            flush();
            try {
                writeFully(ByteBuffer.wrap(data));
                writeFully(ByteBuffer.wrap(new byte[] { '\r', '\n' }));
            } catch (IOException e) {
                LOG.log(System.Logger.Level.ERROR, "AOF write error: " + e.getMessage(), e);
            }
        }
    }

    /**
     * Ensures buffer has at least 'needed' bytes of capacity.
     */
    private void ensureCapacity(int needed) {
        if (buffer.remaining() < needed) {
            flush();
        }
    }

    private void writeFully(ByteBuffer data) throws IOException {
        while (data.hasRemaining()) {
            channel.write(data);
        }
        dirty = true;
    }

    /**
     * Returns number of digits in a number.
     */
    private int numDigits(int num) {
        if (num == 0)
            return 1;
        return (int) Math.log10(num) + 1;
    }

    /**
     * Writes integer to buffer as ASCII.
     */
    private void putNumber(int num) {
        byte[] bytes = String.valueOf(num).getBytes();
        buffer.put(bytes);
    }

    /**
     * Flushes buffer to file if it's getting full.
     */
    private void flushIfNeeded() {
        if (buffer.position() > BUFFER_SIZE - 1024) {
            flush();
        }
    }

    /**
     * Writes all buffered commands to the file (OS page cache, no fsync).
     */
    public void flush() {
        if (!enabled || buffer.position() == 0)
            return;

        try {
            buffer.flip();
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            buffer.clear();
            dirty = true;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "AOF flush error: " + e.getMessage(), e);
        }
    }

    /**
     * Syncs data to disk (fsync).
     */
    public void sync() {
        if (!enabled)
            return;

        flush();
        try {
            channel.force(true);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "AOF sync error: " + e.getMessage(), e);
        }
    }

    /**
     * Closes the AOF file.
     */
    public void close() {
        stopFsyncThread();
        if (channel == null)
            return;

        flush();
        try {
            channel.close();
        } catch (IOException e) {
            // Ignore close errors
        }
        enabled = false;
    }

    /**
     * @return true if AOF is enabled and open.
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * @return The AOF file path.
     */
    public Path getPath() {
        return aofPath;
    }
}
