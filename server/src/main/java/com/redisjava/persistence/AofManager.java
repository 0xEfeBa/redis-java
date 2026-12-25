package com.redisjava.persistence;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

import com.redisjava.datastruct.Db;
import com.redisjava.protocol.RespToken;

/**
 * Append-only file, written the way Redis writes it.
 * <ul>
 *   <li>Commands are collected in memory while the event loop runs them and
 *       written in {@link #beforeSleep()}, before any reply is sent.</li>
 *   <li>If a write or fsync fails, the unwritten bytes are kept and retried, and
 *       {@link #getWriteError()} reports the error: write commands are then
 *       refused with {@code -MISCONF} until the disk works again.</li>
 *   <li>The file is rewritten (compacted) on request ({@code BGREWRITEAOF}) and
 *       automatically when it has grown by {@code auto-aof-rewrite-percentage}
 *       since the last rewrite and is at least {@code auto-aof-rewrite-min-size}.</li>
 * </ul>
 */
public class AofManager {

    private static final System.Logger LOG = System.getLogger(AofManager.class.getName());

    private static final long FSYNC_INTERVAL_MS = 1000;
    private static final int INITIAL_BUFFER = 16 * 1024;
    /** Retry a failed write at most this often, like Redis (once a second). */
    private static final long RETRY_INTERVAL_MS = 1000;

    private static AofManager instance;

    private final Path aofPath;
    private final AofFsyncPolicy fsyncPolicy;
    private volatile FileChannel channel;
    private boolean enabled;

    /** Commands not yet written to the file. */
    private byte[] pending = new byte[INITIAL_BUFFER];
    private int pendingLength;

    private volatile boolean dirty;
    private Thread fsyncThread;

    /** Last write or fsync error, null while the AOF is healthy. */
    private volatile String writeError;
    private long lastRetryMs;
    /** Set when a write failed under appendfsync always: replies of this round must not go out. */
    private boolean fatalThisRound;

    private int rewritePercentage = 100;
    private long rewriteMinSize = 64L * 1024 * 1024;
    /** File size right after the last rewrite (or at startup). */
    private long baseSize;
    private long currentSize;
    private boolean rewriteRequested;

    public static void init(Path aofPath) {
        init(aofPath, AofFsyncPolicy.EVERYSEC);
    }

    public static void init(Path aofPath, AofFsyncPolicy fsyncPolicy) {
        instance = new AofManager(aofPath, fsyncPolicy);
    }

    public static AofManager getInstance() {
        return instance;
    }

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
        this.enabled = false;
    }

    /**
     * Sets the automatic rewrite thresholds.
     *
     * @param percentage growth since the last rewrite that triggers one; 0 turns it off.
     * @param minSize    no automatic rewrite below this file size.
     */
    public void setAutoRewrite(int percentage, long minSize) {
        this.rewritePercentage = Math.max(0, percentage);
        this.rewriteMinSize = Math.max(0, minSize);
    }

    public void open() throws IOException {
        this.channel = FileChannel.open(aofPath,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                StandardOpenOption.APPEND);
        this.enabled = true;
        this.currentSize = channel.size();
        this.baseSize = currentSize;

        if (fsyncPolicy == AofFsyncPolicy.EVERYSEC) {
            fsyncThread = new Thread(this::fsyncLoop, "aof-fsync");
            fsyncThread.setDaemon(true);
            fsyncThread.start();
        }
    }

    // ── Event loop hooks ─────────────────────────────────────────────────

    /**
     * Writes the commands of this event-loop round. Called before replies are
     * sent, so a client never gets a reply for a write that is not in the file.
     */
    public void beforeSleep() {
        if (!enabled)
            return;

        long now = System.currentTimeMillis();
        boolean retrying = writeError != null;
        if (retrying && now - lastRetryMs < RETRY_INTERVAL_MS && fsyncPolicy != AofFsyncPolicy.ALWAYS) {
            return; // keep the data, try again later
        }
        lastRetryMs = now;

        boolean written = writePending();
        if (written && fsyncPolicy == AofFsyncPolicy.ALWAYS && dirty) {
            dirty = false;
            written = force();
        } else if (written && retrying && pendingLength == 0) {
            // A failed fsync is only cleared by a successful one
            written = force();
        }
        if (!written && fsyncPolicy == AofFsyncPolicy.ALWAYS) {
            fatalThisRound = true;
        }
        if (written && writeError != null) {
            LOG.log(System.Logger.Level.WARNING, "AOF write error is solved, accepting writes again");
            writeError = null;
        }

        if (writeError == null && (rewriteRequested || autoRewriteDue())) {
            rewriteRequested = false;
            rewrite();
        }
    }

    /**
     * Reports, once, that writing failed under {@code appendfsync always}. The
     * caller must not send the replies of this round's write commands, as Redis
     * (which exits in this case) never does.
     */
    public boolean takeFatalWriteError() {
        boolean fatal = fatalThisRound;
        fatalThisRound = false;
        return fatal;
    }

    /** @return the last write or fsync error, or null if the AOF is healthy. */
    public String getWriteError() {
        return writeError;
    }

    private boolean autoRewriteDue() {
        if (rewritePercentage <= 0 || currentSize < rewriteMinSize) return false;
        long base = Math.max(baseSize, 1);
        return (currentSize - base) * 100 / base >= rewritePercentage;
    }

    // ── Writing ──────────────────────────────────────────────────────────

    /** @return true if everything pending reached the file. */
    private boolean writePending() {
        if (pendingLength == 0) return true;
        ByteBuffer data = ByteBuffer.wrap(pending, 0, pendingLength);
        try {
            while (data.hasRemaining()) {
                int n = channel.write(data);
                currentSize += n;
                dirty = true;
            }
            pendingLength = 0;
            if (pending.length > 4 * 1024 * 1024) {
                pending = new byte[INITIAL_BUFFER]; // do not keep a huge buffer forever
            }
            return true;
        } catch (IOException e) {
            // Drop only what was written; the rest stays for the next attempt
            int done = data.position();
            System.arraycopy(pending, done, pending, 0, pendingLength - done);
            pendingLength -= done;
            fail("write", e);
            return false;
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

    /** @return true if the fsync succeeded (or there was nothing to sync). */
    private boolean force() {
        FileChannel ch = channel;
        if (ch == null || !ch.isOpen())
            return true;
        try {
            ch.force(false);
            return true;
        } catch (java.nio.channels.ClosedChannelException e) {
            return true; // closed concurrently (shutdown or rewrite), synced elsewhere
        } catch (IOException e) {
            dirty = true;
            fail("fsync", e);
            return false;
        }
    }

    private void fail(String what, IOException e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        if (writeError == null) {
            LOG.log(System.Logger.Level.ERROR, "AOF " + what + " error, refusing writes until it is solved: "
                    + message, e);
        }
        writeError = message;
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

    public void appendCommand(byte[]... args) {
        if (!enabled)
            return;

        int size = 16;
        for (byte[] a : args) size += a.length + 16;
        ensureCapacity(size);
        put('*');
        putNumber(args.length);
        for (byte[] a : args) {
            put('$');
            putNumber(a.length);
            System.arraycopy(a, 0, pending, pendingLength, a.length);
            pendingLength += a.length;
            put('\r');
            put('\n');
        }
    }

    public void appendSet(byte[] key, byte[] value) {
        appendCommand("SET".getBytes(StandardCharsets.US_ASCII), key, value);
    }

    public void appendDel(byte[] key) {
        appendCommand("DEL".getBytes(StandardCharsets.US_ASCII), key);
    }

    private void ensureCapacity(int extra) {
        long needed = (long) pendingLength + extra;
        if (needed <= pending.length) return;
        if (needed > Integer.MAX_VALUE - 8) throw new IllegalStateException("AOF buffer too large");
        int size = pending.length;
        while (size < needed) size = (int) Math.min(Integer.MAX_VALUE - 8L, size * 2L);
        pending = java.util.Arrays.copyOf(pending, size);
    }

    private void put(char c) {
        pending[pendingLength++] = (byte) c;
    }

    /** Writes a number followed by CRLF. */
    private void putNumber(int num) {
        byte[] digits = Integer.toString(num).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(digits, 0, pending, pendingLength, digits.length);
        pendingLength += digits.length;
        put('\r');
        put('\n');
    }

    /** Writes pending commands to the file now. */
    public void flush() {
        if (!enabled)
            return;
        writePending();
    }

    public void sync() {
        if (!enabled)
            return;

        flush();
        try {
            channel.force(true);
        } catch (IOException e) {
            fail("sync", e);
        }
    }

    // ── Rewrite ──────────────────────────────────────────────────────────

    /** Asks for a rewrite at the end of the current event-loop round. */
    public void requestRewrite() {
        rewriteRequested = true;
    }

    /**
     * Rewrites the file now: the whole dataset as the shortest list of
     * commands, written to a temporary file, synced, and moved over the AOF.
     * Commands not yet written are already part of the dataset, so they are
     * dropped. Blocks the event loop while it runs.
     *
     * @return true if the file was rewritten.
     */
    public boolean rewrite() {
        if (!enabled)
            return false;
        Path tmp = aofPath.resolveSibling(aofPath.getFileName() + ".rewrite.tmp");
        long started = System.nanoTime();
        long before = currentSize + pendingLength;
        try {
            long size = AofRewriter.write(Db.getInstance(), tmp);
            FileChannel old = channel;
            Files.move(tmp, aofPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory();
            channel = FileChannel.open(aofPath, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
            try {
                old.close();
            } catch (IOException ignored) {
                // the old file is already replaced
            }
            pendingLength = 0;
            dirty = false;
            currentSize = size;
            baseSize = size;
            writeError = null;
            LOG.log(System.Logger.Level.INFO, String.format("AOF rewritten: %,d -> %,d bytes in %d ms",
                    before, size, (System.nanoTime() - started) / 1_000_000));
            return true;
        } catch (IOException e) {
            LOG.log(System.Logger.Level.ERROR, "AOF rewrite failed, keeping the old file: " + e.getMessage(), e);
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // nothing more to do
            }
            return false;
        }
    }

    /** Makes the rename durable; not every platform can open a directory. */
    private void syncDirectory() {
        Path dir = aofPath.toAbsolutePath().getParent();
        if (dir == null) return;
        try (FileChannel d = FileChannel.open(dir, StandardOpenOption.READ)) {
            d.force(true);
        } catch (IOException | UnsupportedOperationException ignored) {
            // best effort
        }
    }

    /** @return current size of the file in bytes. */
    public long getCurrentSize() {
        return currentSize;
    }

    public void close() {
        stopFsyncThread();
        if (channel == null)
            return;

        writePending();
        try {
            channel.close();
        } catch (IOException e) {
            // Ignore close errors
        }
        enabled = false;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Path getPath() {
        return aofPath;
    }
}
