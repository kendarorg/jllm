package org.kendar.llm.dockerjs;

/**
 * Protocol limits and clocks of the container engine (see PROTOCOL.md). The defaults are the protocol's; tests shrink
 * the times.
 *
 * @param heartbeatMs server and runner heartbeat period
 * @param silenceMs   the runner dies when it hears nothing for this long; the server gives up on a runner silent for
 *                    twice this long
 * @param startMs     time the runner has to send its first message
 * @param daemonKillMs time the in-container daemon has to answer a kill before the container is restarted
 * @param messageBytes cap of one line, both directions
 * @param consoleBytes console output kept
 * @param resultBytes  script value kept
 * @param resultValueBytes tool result kept in a {@code result} message
 * @param codeBytes    script size
 * @param argsBytes    arguments of one call
 * @param maxReplays   redeliveries one run may cause before it counts as flooding
 * @param slotWaitMs   how long a run waits for a free slot when {@code maxConcurrentRuns} are running
 * @param exitMs       how long the server waits, after {@code done}, for the launcher to remove its run and exit
 */
record Tuning(long heartbeatMs, long silenceMs, long startMs, long daemonKillMs, int messageBytes, int consoleBytes,
              int resultBytes, int resultValueBytes, int codeBytes, int argsBytes, int maxReplays, long slotWaitMs,
              long exitMs) {

    static final int VERSION = 1;

    Tuning {
        if (heartbeatMs * 3 > silenceMs) {
            throw new IllegalArgumentException("heartbeatMs * 3 must not exceed silenceMs");
        }
    }

    static Tuning defaults() {
        return new Tuning(5_000, 30_000, 10_000, 3_000, 4 << 20, 50 * 1024, 1 << 20, 1 << 20, 256 * 1024, 1 << 20,
                1_000, 30_000, 6_000);
    }
}
