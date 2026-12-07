package com.vsoundcard.app.shell;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;

import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Entry point that is executed with the shell uid through Shizuku.
 *
 * The app launches it with
 * {@code app_process /system/bin com.vsoundcard.app.shell.ShellAudioMain <mode>}
 * and {@code CLASSPATH} pointing at the app's own APK, so this class is loaded
 * straight out of the installed APK. Because the process runs as shell it holds
 * {@code CAPTURE_AUDIO_OUTPUT}, which is what makes the privileged
 * {@code REMOTE_SUBMIX} recording possible.
 *
 * Modes:
 *  - {@code capture}: record the system mix to stdout as raw 16 bit PCM.
 *  - {@code inject}:  play raw 16 bit PCM read from stdin into the call uplink.
 */
public final class ShellAudioMain {

    private static final int SAMPLE_RATE = 48000;

    private ShellAudioMain() {
    }

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "capture";
        try {
            if ("capture".equals(mode)) {
                capture();
            } else if ("inject".equals(mode)) {
                inject();
            } else {
                System.err.println("unknown mode: " + mode);
            }
        } catch (Throwable t) {
            System.err.println("shell helper error: " + t);
            t.printStackTrace(System.err);
        }
    }

    /** Records the system playback mix straight out of the audio policy mixer. */
    private static void capture() throws Exception {
        int min = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        if (min <= 0) {
            System.err.println("REMOTE_SUBMIX is not supported on this device");
            return;
        }
        AudioRecord record = new AudioRecord(
                MediaRecorder.AudioSource.REMOTE_SUBMIX,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
                min * 4);
        if (record.getState() != AudioRecord.STATE_INITIALIZED) {
            System.err.println("AudioRecord could not be initialised");
            return;
        }
        record.startRecording();
        OutputStream out = new BufferedOutputStream(new FileOutputStream(FileDescriptor.out), 1 << 16);
        byte[] buffer = new byte[4096 * 4];
        System.err.println("shell capture ready");
        while (true) {
            int read = record.read(buffer, 0, buffer.length);
            if (read > 0) {
                out.write(buffer, 0, read);
                out.flush();
            } else if (read < 0) {
                Thread.sleep(20);
            }
        }
    }

    /**
     * Plays the PCM arriving on stdin into the call uplink.
     *
     * {@code USAGE_VOICE_COMMUNICATION} maps to {@code STREAM_VOICE_CALL}, which the
     * audio policy routes to the telephony transmit device while a call is up.
     */
    private static void inject() throws Exception {
        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        AudioAttributes attributes = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build();

        int min = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(min > 0 ? min * 4 : SAMPLE_RATE * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            System.err.println("AudioTrack could not be initialised");
            return;
        }
        track.play();
        System.err.println("shell injection ready");

        InputStream in = System.in;
        byte[] buffer = new byte[8192];
        while (true) {
            int read = in.read(buffer);
            if (read > 0) {
                track.write(buffer, 0, read);
            } else if (read < 0) {
                break;
            }
        }
        track.stop();
    }
}
