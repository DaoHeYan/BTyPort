package android.view;

/** JVM constructor boundary only; does not simulate Android view/IME lifecycle. */
public class View {
    private OnTouchListener listener;
    private boolean pressed;
    private final java.util.List<Runnable> posted = new java.util.ArrayList<>();
    public interface OnTouchListener { boolean onTouch(View view, MotionEvent event); }
    public void setOnTouchListener(OnTouchListener value) { listener = value; }
    public boolean dispatchTouchEvent(MotionEvent event) { return listener != null && listener.onTouch(this, event); }
    public boolean isPressed() { return pressed; }
    public void setPressed(boolean value) { pressed = value; }
    public boolean postDelayed(Runnable action, long delayMillis) { posted.add(action); return true; }
    public boolean removeCallbacks(Runnable action) { return posted.remove(action); }
    public int pendingCallbackCount() { return posted.size(); }
    public int getWidth() { return 1000; }
    public int getHeight() { return 1000; }
    public boolean performClick() { return true; }
}
