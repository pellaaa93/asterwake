package dev.nxnative.android;

import java.util.Locale;

/**
 * PackService's automatic pause (ONDEVICE.md "The service and the screen"), with no Android classes so PackPolicyJvmTest runs it:
 * <ul>
 * <li>battery below 20 % and not charging: the job waits (the card says battery, never heat);</li>
 * <li>one of this app's games runs: the job waits ("play") and goes on when the game ends, so the game has the memory; Android ending the job's process while a game runs
 *     does not count toward the step's failure ({@link #killCounts});</li>
 * <li>heat never pauses it: from thermal status SEVERE (3) the next step starts with ONE worker ({@link #workers}), never none. At critical status Android itself may close the
 *     app; the next start goes on from the step's kept results.</li>
 * </ul>
 * Jobs an older app paused for heat ("thermal") go on by themselves: {@link #reason} no longer returns it.
 */
final class PackPolicy {
    private PackPolicy() {}

    /** PowerManager.THERMAL_STATUS_* (API 29) */
    static final int NONE = 0, LIGHT = 1, MODERATE = 2, SEVERE = 3, CRITICAL = 4, EMERGENCY = 5, SHUTDOWN = 6;
    static final int BATTERY_MIN = 20;

    /** Why the job waits ("battery", "play"), null when it may run. The other arguments are kept for the callers and the tests: heat is not a reason */
    static String reason(int batteryPct, boolean charging, int thermal, String was, boolean heatOverride, boolean gameRunning) {
        return batteryPct < BATTERY_MIN && !charging ? "battery" : gameRunning ? "play" : null;
    }

    /** Whether Android ending the job's process counts toward the step's failure (PackService.MAX_STARTS): not while a game of this app runs, which is what needs the memory */
    static boolean killCounts(boolean gameRunning) { return !gameRunning; }

    /** Whether Go on anyway applies: never, there is no heat pause to lift */
    static boolean canOverride(String reason, int thermal) { return false; }

    /** The workers a step uses: what it would (wanted), one from SEVERE heat, never fewer than one */
    static int workers(int wanted, int thermal) { return thermal >= SEVERE ? 1 : Math.max(1, wanted); }

    // Settings uses requested=0 for Auto. Leave a CPU for the launcher and system, a GiB
    // above the system reserve for the packer, and budget 512 MiB per shader interpreter.
    static int shaderWorkers(int requested, int cores, long available, long threshold, boolean low, int thermal) {
        if (low || thermal >= SEVERE) return 1;
        int cpu = Math.max(1, cores - 1);
        if (thermal >= MODERATE) cpu = Math.max(1, cpu / 2);
        long room = available - threshold - (1L << 30);
        int limit = (int) Math.max(1L, Math.min(cpu, room / (512L << 20)));
        return requested <= 0 ? limit : Math.min(requested, limit);
    }

    static String thermalName(int s) {
        switch (s) {
            case NONE: return "none";
            case LIGHT: return "light";
            case MODERATE: return "moderate";
            case SEVERE: return "severe";
            case CRITICAL: return "critical";
            case EMERGENCY: return "emergency";
            case SHUTDOWN: return "shutdown";
            default: return "unknown";
        }
    }

    /** The readings behind a decision, for the step's log and the card: "thermal status 3 (severe), headroom 0.62, battery 80 %, charging" */
    static String readings(int batteryPct, boolean charging, int thermal, float headroom) {
        return "thermal status " + thermal + " (" + thermalName(thermal) + "), headroom " + (Float.isNaN(headroom) ? "not known" : String.format(Locale.ROOT, "%.2f", headroom))
                + ", battery " + batteryPct + " %" + (charging ? ", charging" : "");
    }
}
