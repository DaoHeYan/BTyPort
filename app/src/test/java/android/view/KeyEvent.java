package android.view;

/** JVM constructor boundary only; does not simulate framework key dispatch. */
public class KeyEvent {
    public static final int ACTION_DOWN = 0;
    public static final int ACTION_UP = 1;
    public static final int KEYCODE_ENTER = 66;
    public static final int KEYCODE_DEL = 67;

    private final int action;
    private final int keyCode;

    public KeyEvent(int action, int keyCode) {
        this.action = action;
        this.keyCode = keyCode;
    }

    public int getAction() { return action; }
    public int getKeyCode() { return keyCode; }
    public int getUnicodeChar() { return 0; }
    public boolean isCtrlPressed() { return false; }
    public boolean isAltPressed() { return false; }
    public boolean isMetaPressed() { return false; }
}
