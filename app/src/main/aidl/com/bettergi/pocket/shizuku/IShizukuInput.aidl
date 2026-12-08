// Touch injection interface implemented in the shell process (UID 2000) started by Shizuku.
// Only primitive arrays cross the process boundary; MotionEvent is never parcelled,
// which avoids Parcelable version differences between the app and the shell process.
package com.bettergi.pocket.shizuku;

interface IShizukuInput {
    /** Touchscreen deviceId used for injection; 0 when no real touchscreen is found. */
    int touchDeviceId();

    /** Human readable backend description for diagnostics (reflection or Instrumentation). */
    String describe();

    /**
     * Package name of the app currently in the foreground, or an empty string when unknown.
     * Runs in the shell process, so it needs no extra permission in the app.
     */
    String foregroundPackage();

    /** Press or move a named pointer. First pointer sends ACTION_DOWN, others ACTION_POINTER_DOWN. */
    boolean down(String id, int x, int y);

    /** Move an already pressed pointer (ACTION_MOVE). Returns false when the pointer is unknown. */
    boolean move(String id, int x, int y);

    /** Lift a named pointer. Unknown pointer returns true (already lifted); only injection failure returns false. */
    boolean up(String id);

    /** Lift every pointer and clear the internal state. */
    boolean releaseAll();

    /** Drop the internal state without injecting; used for a hard reset after an injection failure. */
    void reset();

    /**
     * Drop a single named pointer from the internal state without injecting.
     * Used when lifting that pointer failed, so the other held pointers keep working.
     */
    void forget(String id);
}
