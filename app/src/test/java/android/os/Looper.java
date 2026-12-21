package android.os;

/** Deterministic JVM main loop; never packaged in the app. */
public class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
    public static Looper myLooper() { return MAIN; }
    public Thread getThread() { return Thread.currentThread(); }
}
