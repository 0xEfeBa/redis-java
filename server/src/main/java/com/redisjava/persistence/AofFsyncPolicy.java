package com.redisjava.persistence;

/**
 * When the AOF is forced to disk, mirroring Redis's {@code appendfsync}.
 * <p>
 * In every mode the buffered commands are written to the file (OS page cache)
 * before the event loop sleeps, so replies are only sent for commands already
 * in the file and a crash of the server process loses nothing. The policy only
 * decides how much an OS crash or power loss can lose.
 * </p>
 */
public enum AofFsyncPolicy {
    /** fsync after every event loop iteration: safest, slowest. */
    ALWAYS,
    /** fsync once per second on a background thread: at most ~1 s lost on OS crash. */
    EVERYSEC,
    /** never fsync explicitly; the OS flushes when it wants. */
    NO;

    /**
     * Parses a Redis-style value ("always", "everysec", "no").
     *
     * @param value The value, case-insensitive.
     * @return The policy.
     * @throws IllegalArgumentException for unknown values.
     */
    public static AofFsyncPolicy parse(String value) {
        switch (value.toLowerCase()) {
            case "always":
                return ALWAYS;
            case "everysec":
                return EVERYSEC;
            case "no":
                return NO;
            default:
                throw new IllegalArgumentException("Expected always, everysec or no, got: " + value);
        }
    }
}
