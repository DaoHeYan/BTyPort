package android.os;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Queued callbacks and explicit time advancement, without real sleeping or Android Binder. */
public class Handler {
    public interface Callback { boolean handleMessage(Message message); }
    private static class Pending {
        final Runnable task;
        final long due;
        Pending(Runnable task, long due) { this.task = task; this.due = due; }
    }
    private static final List<Pending> tasks = new ArrayList<>();
    private final Looper looper;
    public Handler(Looper looper) { this.looper = looper; }
    public Handler(Looper looper, Callback callback, boolean async) { this(looper); }
    public static Handler createAsync(Looper looper) { return new Handler(looper); }
    public Looper getLooper() { return looper; }
    public boolean post(Runnable task) { return postDelayed(task, 0); }
    public boolean postDelayed(Runnable task, long delay) {
        synchronized (Handler.class) { tasks.add(new Pending(task, SystemClock.now + delay)); }
        return true;
    }
    public void removeCallbacks(Runnable task) { synchronized (Handler.class) { tasks.removeIf(p -> p.task == task); } }
    public static synchronized void reset() { tasks.clear(); SystemClock.now = 0; }
    public static synchronized int pendingCount() { return tasks.size(); }
    public static synchronized void advanceBy(long ms) {
        long target = SystemClock.now + ms;
        while (true) {
            Pending next = tasks.stream().filter(p -> p.due <= target)
                .min(Comparator.comparingLong(p -> p.due)).orElse(null);
            if (next == null) break;
            tasks.remove(next);
            SystemClock.now = next.due;
            next.task.run();
        }
        SystemClock.now = target;
    }
}
