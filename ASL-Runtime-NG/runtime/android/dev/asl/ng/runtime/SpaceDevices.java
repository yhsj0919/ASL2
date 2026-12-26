package dev.asl.ng.runtime;

import android.content.Context;
import android.Manifest;
import android.content.pm.PackageManager;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Handler;
import android.os.Looper;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import java.io.IOException;
import java.util.List;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** Process-local device grants and leases. The ASL caller owns the authorization UI. */
public final class SpaceDevices {
    public record Acceleration(long timestampNanos, float x, float y, float z) {}
    public record AccelerationReading(long sequence, Acceleration sample) {}
    public enum Kind { MICROPHONE, ACCELEROMETER }
    public enum Access { UNAVAILABLE, UNAUTHORIZED, AVAILABLE, IN_USE, BUSY }
    public record Device(String id, String name) {}
    public record Discovery(Kind kind, List<Device> devices, String format, Access access) {}

    public static List<AudioDeviceInfo> microphoneInputs(Context context) {
        var manager = context.getSystemService(AudioManager.class);
        if (manager == null) return List.of();
        return java.util.Arrays.stream(manager.getDevices(AudioManager.GET_DEVICES_INPUTS))
                .filter(device -> device.isSource() && device.getType() != AudioDeviceInfo.TYPE_REMOTE_SUBMIX
                        && device.getType() != AudioDeviceInfo.TYPE_TELEPHONY)
                .toList();
    }

    public List<Discovery> discover(LinuxSpace space) {
        synchronized (LinuxSpace.class) {
            synchronized (this) {
                var inputs = microphoneInputs(context).stream().map(device ->
                        new Device(Integer.toString(device.getId()), device.getProductName().toString())).toList();
                Sensor sensor = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                var acceleration = sensor == null ? List.<Device>of()
                        : List.of(new Device("default", sensor.getName()));
                var id = space.id();
                boolean ready = space.isReady();
                boolean ownsMicrophone = microphone != null && microphone.space.equals(id);
                boolean hasAccelerometer = leases.stream().anyMatch(lease -> lease.space.equals(id));
                return List.of(
                        new Discovery(Kind.MICROPHONE, inputs, "PCM s16le · 48 kHz · 1 channel",
                                access(ready && !inputs.isEmpty(), audioPermission() && microphoneGrants.contains(id),
                                        ownsMicrophone, microphone != null && !ownsMicrophone)),
                        new Discovery(Kind.ACCELEROMETER, acceleration, "XYZ · m/s² · monotonic ns",
                                access(ready && !acceleration.isEmpty(), granted.contains(id), hasAccelerometer, false)));
            }
        }
    }

    static Access access(boolean available, boolean authorized, boolean owned, boolean busy) {
        if (!available) return Access.UNAVAILABLE;
        if (!authorized) return Access.UNAUTHORIZED;
        if (owned) return Access.IN_USE;
        return busy ? Access.BUSY : Access.AVAILABLE;
    }

    private static SpaceDevices instance;
    private final Context context;
    private final SensorManager sensors;
    private final Set<LinuxSpace.Id> granted = new HashSet<>();
    private final Set<Accelerometer> leases = new HashSet<>();
    private final Set<LinuxSpace.Id> microphoneGrants = new HashSet<>();
    private Microphone microphone;

    private SpaceDevices(Context context) {
        this.context = context.getApplicationContext();
        sensors = this.context.getSystemService(SensorManager.class);
    }

    public static synchronized SpaceDevices get(Context context) {
        if (instance == null) instance = new SpaceDevices(context);
        return instance;
    }

    public void authorizeAccelerometer(LinuxSpace space) throws IOException {
        synchronized (LinuxSpace.class) {
            if (!space.isReady()) throw failure(NgFailure.Code.NOT_READY, "空间未就绪");
            synchronized (this) {
                granted.add(space.id());
            }
        }
    }

    public synchronized void revokeAccelerometer(LinuxSpace.Id space) {
        granted.remove(space);
        for (Accelerometer lease : Set.copyOf(leases)) {
            if (lease.space.equals(space)) lease.release(NgFailure.Code.REVOKED);
        }
    }

    public Accelerometer openAccelerometer(LinuxSpace space) throws IOException {
        synchronized (LinuxSpace.class) {
            if (!space.isReady()) throw failure(NgFailure.Code.NOT_READY, "空间未就绪");
            synchronized (this) {
                if (!granted.contains(space.id())) throw failure(NgFailure.Code.ACCESS_DENIED, "加速度计未授权");
                Sensor sensor = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
                if (sensor == null) throw failure(NgFailure.Code.UNAVAILABLE, "Android 加速度计不可用");
                var lease = new Accelerometer(space.id());
                try {
                    if (!sensors.registerListener(lease.listener, sensor, SensorManager.SENSOR_DELAY_NORMAL,
                            new Handler(Looper.getMainLooper())))
                        throw failure(NgFailure.Code.UNAVAILABLE, "无法订阅 Android 加速度计");
                } catch (SecurityException denied) {
                    throw NgFailure.classify(NgFailure.Operation.DEVICE, denied, NgFailure.Code.ACCESS_DENIED);
                }
                leases.add(lease);
                return lease;
            }
        }
    }

    private static NgFailure failure(NgFailure.Code code, String message) {
        return new NgFailure(NgFailure.Operation.DEVICE, code, message);
    }

    @FunctionalInterface
    public interface MicrophoneProvider { MicrophoneStream open() throws IOException; }

    public interface MicrophoneStream extends AutoCloseable {
        long deliveredFrames();
        @Override void close();
    }

    private boolean audioPermission() {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    public void authorizeMicrophone(LinuxSpace space) throws NgFailure {
        synchronized (LinuxSpace.class) {
            if (!space.isReady()) throw failure(NgFailure.Code.NOT_READY, "空间未就绪");
            synchronized (this) {
                if (!audioPermission()) throw failure(NgFailure.Code.ACCESS_DENIED, "Android 麦克风未授权");
                microphoneGrants.add(space.id());
            }
        }
    }

    public synchronized void revokeMicrophone(LinuxSpace.Id space) {
        microphoneGrants.remove(space);
        if (microphone != null && microphone.space.equals(space)) microphone.release(NgFailure.Code.REVOKED);
    }

    public Microphone openMicrophone(LinuxSpace space, MicrophoneProvider provider) throws IOException {
        synchronized (LinuxSpace.class) {
            if (!space.isReady()) throw failure(NgFailure.Code.NOT_READY, "空间未就绪");
            synchronized (this) {
                if (!audioPermission() || !microphoneGrants.contains(space.id()))
                    throw failure(NgFailure.Code.ACCESS_DENIED, "空间麦克风未授权");
                if (microphone != null) throw failure(NgFailure.Code.BUSY, "麦克风正在使用");
                try {
                    microphone = new Microphone(space.id(), provider.open());
                    return microphone;
                } catch (IOException | SecurityException error) {
                    throw NgFailure.classify(NgFailure.Operation.DEVICE, error, NgFailure.Code.UNAVAILABLE);
                }
            }
        }
    }

    public final class Microphone implements AutoCloseable {
        private final LinuxSpace.Id space;
        private final MicrophoneStream stream;
        private NgFailure.Code closed;

        private Microphone(LinuxSpace.Id space, MicrophoneStream stream) {
            this.space = space;
            this.stream = stream;
        }

        public long deliveredFrames() throws NgFailure {
            synchronized (SpaceDevices.this) {
                if (!audioPermission()) revokeMicrophone(space);
                if (closed != null) throw failure(closed, "麦克风连接已关闭");
                return stream.deliveredFrames();
            }
        }

        private void release(NgFailure.Code reason) {
            if (closed != null) return;
            closed = reason;
            try {
                stream.close();
            } finally {
                microphone = null;
            }
        }

        @Override public void close() {
            synchronized (SpaceDevices.this) {
                release(NgFailure.Code.UNAVAILABLE);
            }
        }
    }

    public final class Accelerometer implements AutoCloseable {
        private final LinuxSpace.Id space;
        private NgFailure.Code closed;
        private AccelerationReading latest;
        private long sequence;
        private final SensorEventListener listener = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent event) {
                synchronized (SpaceDevices.this) {
                    if (closed == null && (latest == null || event.timestamp > latest.sample().timestampNanos())) {
                        latest = new AccelerationReading(++sequence, new Acceleration(event.timestamp,
                                event.values[0], event.values[1], event.values[2]));
                    }
                }
            }
            @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}
        };

        private Accelerometer(LinuxSpace.Id space) { this.space = space; }

        public Optional<Acceleration> latest() throws NgFailure {
            return reading().map(AccelerationReading::sample);
        }

        public Optional<AccelerationReading> reading() throws NgFailure {
            synchronized (SpaceDevices.this) {
                if (closed != null) throw failure(closed, closed == NgFailure.Code.REVOKED
                        ? "加速度计授权已撤销" : "加速度计连接已关闭");
                return Optional.ofNullable(latest);
            }
        }

        private void release(NgFailure.Code reason) {
            if (closed != null) return;
            closed = reason;
            latest = null;
            sensors.unregisterListener(listener);
            leases.remove(this);
        }

        @Override public void close() {
            synchronized (SpaceDevices.this) {
                release(NgFailure.Code.UNAVAILABLE);
            }
        }
    }
}
