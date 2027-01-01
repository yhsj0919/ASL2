import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.MotionEvent;
import java.lang.reflect.Method;

/** 仅通过 adb shell 的 app_process 运行。一次真实的按下和抬起，跨屏时保持 downTime。
 * 可选 clampWidth 模拟绝对坐标被限制在发起屏、但仍上报相对位移的鼠标。 */
public final class NgDualDrag {
    private final Object manager;
    private final Method inject, setDisplay;
    private final MotionEvent.PointerProperties[] props = { new MotionEvent.PointerProperties() };
    private final MotionEvent.PointerCoords[] coords = { new MotionEvent.PointerCoords() };
    private int count, accepted;
    private long down;
    private final int device;
    private int lastDisplay;
    private float lastX, lastY;
    private int clampWidth;

    NgDualDrag(int mouseId) throws Exception {
        Class<?> im;
        try { im = Class.forName("android.hardware.input.InputManagerGlobal"); }
        catch (ClassNotFoundException e) { im = Class.forName("android.hardware.input.InputManager"); }
        manager = im.getMethod("getInstance").invoke(null);
        inject = im.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplay = MotionEvent.class.getMethod("setDisplayId", int.class);
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_MOUSE;
        device = mouseId;
    }

    boolean send(int id, int action, float x, float y) throws Exception {
        boolean held = action != MotionEvent.ACTION_UP;
        MotionEvent.PointerCoords c = coords[0];
        c.clear(); c.x = x; c.y = y; c.pressure = held ? 1 : 0; c.size = 1;
        if (clampWidth > 0 && action != MotionEvent.ACTION_DOWN) {
            c.x = Math.max(0, Math.min(clampWidth - 1, x));
            c.setAxisValue(MotionEvent.AXIS_RELATIVE_X, x - lastX);
        }
        long now = SystemClock.uptimeMillis();
        MotionEvent e = MotionEvent.obtain(down, now, action, 1, props, coords, 0,
            held ? MotionEvent.BUTTON_PRIMARY : 0, 1f, 1f, device, 0, InputDevice.SOURCE_MOUSE, 0);
        try {
            setDisplay.invoke(e, id);
            // WAIT_FOR_RESULT avoids the asynchronous API claiming every injection worked.
            boolean ok = Boolean.TRUE.equals(inject.invoke(manager, e, 1));
            count++;
            if (ok) { accepted++; lastDisplay = id; lastX = x; lastY = y; }
            if (action != MotionEvent.ACTION_MOVE || !ok && count - accepted <= 2) {
                System.out.println("event=" + action + " id=" + id + " x=" + x + " y=" + y +
                    " time=" + now + " down=" + down + " accepted=" + ok);
            }
            return ok;
        } finally { e.recycle(); }
    }

    void segment(int id, int x0, int y0, int x1, int y1, int ms, boolean seam) throws Exception {
        int steps = Math.max(1, ms / 16);
        long start = SystemClock.uptimeMillis();
        int n = accepted;
        for (int i = seam ? 0 : 1; i <= steps; i++) {
            SystemClock.sleep(Math.max(0, start + ms * i / steps - SystemClock.uptimeMillis()));
            float f = (float)i / steps;
            send(id, MotionEvent.ACTION_MOVE, x0 + (x1-x0)*f, y0 + (y1-y0)*f);
        }
        System.out.println("display=" + id + " MOVE.accepted=" + (accepted-n) + "/" + (steps + (seam ? 1 : 0)));
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 10 || args.length > 13) {
            throw new IllegalArgumentException("NgDualDrag fromId startX startY edgeX edgeY toId enterX enterY endX endY [msEachSide=650] [mouseId=0] [clampWidth=0]");
        }
        int[] p = new int[13]; p[10] = 650;
        for (int i=0; i<args.length; i++) p[i] = Integer.parseInt(args[i]);
        if (p[10] < 50 || p[10] > 10000) throw new IllegalArgumentException("msEachSide must be 50..10000");
        NgDualDrag m = new NgDualDrag(p[11]);
        m.clampWidth = p[12];
        m.down = SystemClock.uptimeMillis();
        if (!m.send(p[0], MotionEvent.ACTION_DOWN, p[1], p[2])) throw new IllegalStateException("DOWN rejected");
        try {
            m.segment(p[0],p[1],p[2],p[3],p[4],p[10],false);
            m.segment(p[5],p[6],p[7],p[8],p[9],p[10],true);
        } finally {
            // If the second display rejects motion, release on the last accepting one.
            SystemClock.sleep(16);
            m.send(m.lastDisplay, MotionEvent.ACTION_UP, m.lastX, m.lastY);
        }
        System.out.println("total.accepted=" + m.accepted + "/" + m.count);
        if (m.count != m.accepted) System.exit(2);
    }
}
