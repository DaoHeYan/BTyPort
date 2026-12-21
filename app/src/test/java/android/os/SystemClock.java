package android.os;

/** One awake clock for controlled Handler/coroutine deadlines. */
public class SystemClock {
    public static long now;
    public static long uptimeMillis() { return now; }
    public static long elapsedRealtime() { return now; }
}
