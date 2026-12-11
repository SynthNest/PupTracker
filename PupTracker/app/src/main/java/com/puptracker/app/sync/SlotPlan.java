package com.puptracker.app.sync;

/**
 * How often the phone wakes for a direct-connection slot (a "meeting" with a partner's phone over the internet) when
 * relay letters don't reach every partner. Both phones work the slots out from the clock alone: a slot starts at every
 * multiple of the interval since 1970, so a phone with longer intervals still meets one with shorter ones, as long as
 * each interval divides the longer ones (30 s, 2, 6, 30, 60 minutes all do). That's what lets one phone slow down
 * without asking the other, older apps included.
 *
 * <p>2.15.0: a partner who hasn't been met for hours (their phone is off, or away from any network that lets a direct
 * connection through) no longer costs a wake-up every 6 minutes, day and night: after 6 hours apart the slots come every
 * 30 minutes, after 2 days every hour. Using the app, or something new to send in the last hour, brings back the 2-minute
 * slots at once. Plain Java, unit tested.
 */
public final class SlotPlan {
    static final long WINDOW_MS = 30_000;              // the app in front: every half minute
    static final long RECENT_MS = 2 * 60_000;          // used lately, or something new to send
    static final long IDLE_MS = 6 * 60_000;            // the usual background slot
    static final long APART_MS = 30 * 60_000;          // not met for APART_AFTER_MS
    static final long LONG_APART_MS = 60 * 60_000;     // not met for LONG_APART_AFTER_MS
    static final long RECENT_USE_MS = 30 * 60_000;
    static final long KEEN_MS = 60 * 60_000;           // something to send keeps the short slots this long
    static final long APART_AFTER_MS = 6 * 3600_000L;
    static final long LONG_APART_AFTER_MS = 2 * 24 * 3600_000L;

    private SlotPlan() {}

    /**
     * @param waitingFor how long since the newest change waiting to be sent (-1: nothing waits)
     * @param sinceActive how long since this phone was used or synced
     * @param sinceMet how long since the partners that letters don't reach were last synced with (the shortest)
     */
    public static long every(boolean foreground, long waitingFor, long sinceActive, long sinceMet) {
        if (foreground) return WINDOW_MS;
        if (sinceActive < RECENT_USE_MS || (waitingFor >= 0 && waitingFor < KEEN_MS)) return RECENT_MS;
        if (sinceMet >= LONG_APART_AFTER_MS) return LONG_APART_MS;
        if (sinceMet >= APART_AFTER_MS) return APART_MS;
        return IDLE_MS;
    }

    /** The first slot at or after now (a slot just begun, up to 1.5 s ago, still counts). */
    public static long next(long now, long every) {
        long start = now - now % every;
        if (now - start > 1500) start += every;
        return start;
    }
}
