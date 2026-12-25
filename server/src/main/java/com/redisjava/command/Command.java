package com.redisjava.command;

import com.redisjava.network.Connection;
import com.redisjava.protocol.RespToken;

/**
 * Interface for Redis command implementations.
 * <p>
 * The flags mirror Redis's command flags. The protocol handler uses them to
 * check {@code maxmemory} before a command runs and to log write commands to
 * the AOF after they run, so individual commands do not do either.
 * </p>
 */
public interface Command {

    /**
     * Executes the command.
     *
     * @param connection The client connection (for writing responses).
     * @param args       The command arguments (including command name at index 0).
     */
    void execute(Connection connection, RespToken[] args);

    /**
     * @return true if the command may modify data. Its arguments are appended to
     *         the AOF after it runs, unless {@link #propagatesItself()} is true.
     */
    default boolean isWrite() {
        return false;
    }

    /**
     * @return true if the command may use more memory (Redis's {@code denyoom}):
     *         when over {@code maxmemory} and eviction cannot free enough, it is
     *         rejected with an OOM error before it runs.
     */
    default boolean denyOom() {
        return false;
    }

    /**
     * @return true if the command writes its own effects to the AOF instead of
     *         its arguments, because replaying the arguments later would give a
     *         different result (for example a relative TTL).
     */
    default boolean propagatesItself() {
        return false;
    }
}
