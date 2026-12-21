package android.view;

/** Deterministic single-pointer event fixture; real framework coverage lives in androidTest. */
public class MotionEvent {
    public static final int ACTION_DOWN = 0, ACTION_UP = 1, ACTION_MOVE = 2, ACTION_CANCEL = 3,
        ACTION_POINTER_DOWN = 5, ACTION_POINTER_UP = 6;
    public static final int INVALID_POINTER_ID = -1;
    private final int action;
    private final int actionIndex;
    private final int[] ids;
    private final float[] xs, ys;
    public MotionEvent(int action, float x, float y) {
        this(action, 0, new int[]{0}, new float[]{x}, new float[]{y});
    }
    public MotionEvent(int action, int actionIndex, float[] xs, float[] ys) {
        this(action, actionIndex, defaultIds(xs.length), xs, ys);
    }
    public MotionEvent(int action, int actionIndex, int[] ids, float[] xs, float[] ys) {
        this.action = action;
        this.actionIndex = actionIndex;
        this.ids = ids;
        this.xs = xs;
        this.ys = ys;
    }
    private static int[] defaultIds(int count) {
        int[] out = new int[count];
        for (int i = 0; i < count; i++) out[i] = i;
        return out;
    }
    public int getActionMasked() { return action; }
    public int getActionIndex() { return actionIndex; }
    public int getPointerCount() { return xs.length; }
    public int getPointerId(int pointerIndex) { return ids[pointerIndex]; }
    public int findPointerIndex(int pointerId) {
        for (int i = 0; i < ids.length; i++) if (ids[i] == pointerId) return i;
        return -1;
    }
    public float getX() { return xs[0]; }
    public float getY() { return ys[0]; }
    public float getX(int index) { return xs[index]; }
    public float getY(int index) { return ys[index]; }
}
