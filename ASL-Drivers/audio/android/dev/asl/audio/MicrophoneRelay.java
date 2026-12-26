package dev.asl.audio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioDeviceInfo;
import android.media.MediaRecorder;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import dev.asl.ng.runtime.SpaceDevices;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;

/** Android AudioRecord to the PulseAudio PCM source FIFO. Only NG opens a granted stream. */
public final class MicrophoneRelay implements SpaceDevices.MicrophoneStream {
    private static final int RATE = 48_000;
    private static final int CHUNK_BYTES = 1_920;
    private final Context context;
    private final AudioRecord input;
    private final FileDescriptor output;
    private boolean closed;
    private long frames;

    public record Input(int id, String name) {}

    public static java.util.List<Input> inputs(Context context) {
        return SpaceDevices.microphoneInputs(context).stream()
                .map(device -> new Input(device.getId(), device.getProductName().toString()))
                .toList();
    }

    private static AudioDeviceInfo requestedInput(Context context, int id) throws IOException {
        if (id == 0) return null;
        for (var device : SpaceDevices.microphoneInputs(context))
            if (device.getId() == id) return device;
        throw new IOException("所选输入设备已断开");
    }

    private MicrophoneRelay(Context context, AudioRecord input, FileDescriptor output) {
        this.context = context.getApplicationContext();
        this.input = input;
        this.output = output;
    }

    @SuppressLint("MissingPermission")
    public static MicrophoneRelay open(Context context, File pipe, int inputId) throws IOException {
        var preferred = requestedInput(context, inputId);
        int mono = AudioFormat.CHANNEL_IN_MONO;
        int pcm = AudioFormat.ENCODING_PCM_16BIT;
        int minimum = AudioRecord.getMinBufferSize(RATE, mono, pcm);
        if (minimum <= 0) throw new IOException("麦克风无法提供 48 kHz 单声道 PCM");
        FileDescriptor fd;
        try {
            fd = Os.open(pipe.getPath(), OsConstants.O_WRONLY | OsConstants.O_NONBLOCK | OsConstants.O_CLOEXEC
                    | OsConstants.O_NOFOLLOW, 0);
        } catch (ErrnoException error) {
            throw new IOException("无法连接 PulseAudio 麦克风管道", error);
        }
        try {
            if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) {
                closeFd(fd);
                throw new IOException("PCM 来源不是 FIFO");
            }
        } catch (ErrnoException error) {
            closeFd(fd);
            throw new IOException("无法检查 PulseAudio 麦克风管道", error);
        }
        AudioRecord record = null;
        try {
            record = new AudioRecord(MediaRecorder.AudioSource.MIC, RATE, mono, pcm, Math.max(minimum, CHUNK_BYTES * 2));
            if (record.getState() != AudioRecord.STATE_INITIALIZED) throw new IOException("麦克风初始化失败");
            if (preferred != null && !record.setPreferredDevice(preferred))
                throw new IOException("Android 拒绝所选输入设备");
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IOException("麦克风未开始采集");
            var relay = new MicrophoneRelay(context, record, fd);
            new Thread(relay::capture, "ng-microphone-capture").start();
            return relay;
        } catch (IOException | RuntimeException error) {
            if (record != null) record.release();
            closeFd(fd);
            if (error instanceof IllegalStateException) throw new IOException("无法开始麦克风采集", error);
            throw error;
        }
    }

    private void capture() {
        byte[] data = new byte[CHUNK_BYTES];
        try {
            while (pump(data)) Thread.sleep(5);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ErrnoException | IOException | RuntimeException error) {
            Log.w("NGMic", "Capture stream ended", error);
        } finally {
            close();
        }
    }

    private synchronized boolean pump(byte[] data) throws ErrnoException, IOException {
        if (closed || context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            return false;
        int count = input.read(data, 0, data.length, AudioRecord.READ_NON_BLOCKING);
        if (count < 0) return false;
        if (count > 0) {
            try {
                frames += Os.write(output, data, 0, count) / 2;
            } catch (ErrnoException error) {
                if (error.errno == OsConstants.EPIPE) return false;
                if (error.errno != OsConstants.EAGAIN) throw error;
            }
        }
        return true;
    }

    @Override public synchronized long deliveredFrames() { return frames; }

    public synchronized int routedInput() {
        var device = closed ? null : input.getRoutedDevice();
        return device == null ? 0 : device.getId();
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            input.stop();
        } catch (IllegalStateException ignored) {
            // Android may already have stopped the source on permission loss.
        } finally {
            try {
                input.release();
            } finally {
                closeFd(output);
                Log.i("NGMic", "released PCM frames=" + frames);
            }
        }
    }

    private static void closeFd(FileDescriptor fd) {
        try {
            Os.close(fd);
        } catch (ErrnoException error) {
            Log.w("NGMic", "Could not close PCM pipe", error);
        }
    }
}
