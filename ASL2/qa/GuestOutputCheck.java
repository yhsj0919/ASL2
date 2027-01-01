import dev.asl.ng.runtime.GuestOutput;
import dev.asl.ng.runtime.GuestOutput.Mode;

// 在 debug 的 javac 输出目录和 android.jar 组成的类路径上运行，不连接设备。
class GuestOutputCheck {
    static void check(Mode value, int w, int h, int dpi, int milliHz) {
        if (!value.equals(new Mode(w, h, dpi, milliHz))) throw new AssertionError(value);
    }

    public static void main(String[] args) {
        // 主屏档位来自本屏，支持 144 Hz 不等于应把当前 120 Hz 提到 144 Hz。
        rate(120, 120, 0, 60, 90, 144);
        rate(119.88f, 59.94f, 119.88f, 90, 119.88f);
        rate(90, 90, 120, 60, 144);
        rate(144, 144, 120, 60, 120);
        rate(60, 60, 0);
        rate(0, Float.NaN, 120, 120);
        check(GuestOutput.mode(1280, 720, 160, 60, 0, 0), 1280, 720, 96, 60000);
        check(GuestOutput.mode(1920, 1080, 240, 59.94f, 0, 0), 1920, 1080, 144, 59940);
        check(GuestOutput.mode(2560, 1440, 320, 60, 0, 0), 2560, 1440, 192, 60000);
        // 同一屏只换密度也必须触发重配。逻辑宽 1707 回算缓冲宽 2561。
        check(GuestOutput.mode(2560, 1440, 240, 60, 0, 0), 2561, 1440, 144, 60000);
        check(GuestOutput.mode(1440, 2560, 320, 120, 1920, 144), 1080, 1920, 144, 120000);
        check(GuestOutput.mode(1600, 1000, 200, Float.NaN, 3840, 0), 1600, 1000, 120, 60000);
        check(GuestOutput.mode(1280, 800, 0, 0, 0, 0), 1280, 800, 96, 60000);
    }

    static void rate(float expected, float active, float previous, float... alternatives) {
        float actual = GuestOutput.primaryLayerRate(active, previous, alternatives);
        if (actual != expected) throw new AssertionError(actual + " != " + expected);
    }
}
