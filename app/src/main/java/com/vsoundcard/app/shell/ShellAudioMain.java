package com.vsoundcard.app.shell;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Looper;

import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;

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
 *  - {@code injector}: **the virtual microphone** — register an injector audio policy
 *    (AOSP {@code MIX_TYPE_RECORDERS}) so that every app capturing with
 *    VOICE_COMMUNICATION / MIC / DEFAULT hears the PCM arriving on stdin instead of
 *    the phone's microphone. This is how the live companion app ends up recording our
 *    processed voice, and it never touches the physical mic, so there is no
 *    "microphone is busy" conflict with it.
 *
 *    The trick (AOSP {@code AudioPolicy.addressForTag}): the injector track is an
 *    ordinary AudioTrack with {@code USAGE_VIRTUAL_SOURCE} and the tag
 *    {@code "addr=" + registrationId}; the framework then routes every matching
 *    recording to it.
 */
public final class ShellAudioMain {

    private static final int SAMPLE_RATE = 48000;

    /** AudioAttributes.USAGE_VIRTUAL_SOURCE —— not in the public SDK, but setUsage accepts it. */
    private static final int USAGE_VIRTUAL_SOURCE = 15;

    /** AudioMixingRule.RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET */
    private static final int RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x2;

    /** AudioMixingRule.MIX_ROLE_INJECTOR */
    private static final int MIX_ROLE_INJECTOR = 1;

    /** AudioMix.ROUTE_FLAG_LOOP_BACK —— the shell holds MODIFY_AUDIO_ROUTING, so no projection token is needed. */
    private static final int ROUTE_FLAG_LOOP_BACK = 0x2;

    private ShellAudioMain() {
    }

    public static void main(String[] args) {
        String mode = args.length > 0 ? args[0] : "capture";
        try {
            if ("capture".equals(mode)) {
                capture();
            } else if ("inject".equals(mode)) {
                inject();
            } else if ("injector".equals(mode)) {
                injector();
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

    /**
     * The virtual microphone: an injector policy that replaces the microphone of every
     * app capturing with VOICE_COMMUNICATION / MIC / DEFAULT / VOICE_RECOGNITION.
     *
     * Steps (all the hidden APIs live in {@code android.media.audiopolicy}, non-SDK):
     * 1. mixing rule with {@code RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET} -> MIX_TYPE_RECORDERS
     *    (AOSP calls that role "injector");
     * 2. mix with {@code ROUTE_FLAG_LOOP_BACK} and no device -> the framework turns it into
     *    an IN_REMOTE_SUBMIX;
     * 3. policy with that mix, registered through {@code AudioManager.registerAudioPolicy};
     * 4. injector track = AudioTrack(USAGE_VIRTUAL_SOURCE, tag "addr=" + regId).
     */
    private static void injector() throws Exception {
        // A bare app_process main thread has no Looper, and the framework creates handlers
        // on the calling thread -> without this it dies with "Can't create handler inside thread".
        Looper.prepareMainLooper();

        Context context = systemContext();
        AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audioManager == null) {
            System.err.println("no AudioManager in the shell process");
            return;
        }

        AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();

        // 1) mixing rule
        Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object ruleBuilder = ruleBuilderClass.getDeclaredConstructor().newInstance();
        // Android 14+ states the role outright; older versions infer it from the rules.
        try {
            ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(ruleBuilder, MIX_ROLE_INJECTOR);
        } catch (Throwable ignored) {
            // no such method here, the rules already say it
        }
        Method setPreset = AudioAttributes.Builder.class.getMethod("setCapturePreset", int.class);
        Method addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes.class, int.class);
        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.VOICE_RECOGNITION
        };
        for (int source : sources) {
            AudioAttributes.Builder attributes = new AudioAttributes.Builder();
            setPreset.invoke(attributes, source);
            addRule.invoke(ruleBuilder, attributes.build(), RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET);
        }
        Object rule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

        // 2) mix
        Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
        Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mixBuilder = mixBuilderClass.getDeclaredConstructor(rule.getClass()).newInstance(rule);
        mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
        mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK);
        Object mix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

        // 3) policy
        Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
        Object policyBuilder = policyBuilderClass.getDeclaredConstructor(Context.class).newInstance(context);
        policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, mix);
        try {
            policyBuilderClass.getMethod("setLooper", Looper.class).invoke(policyBuilder, Looper.myLooper());
        } catch (Throwable ignored) {
        }
        Object policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);

        int status = (Integer) AudioManager.class
                .getMethod("registerAudioPolicy", policy.getClass())
                .invoke(audioManager, policy);
        if (status != 0) {
            System.err.println("registerAudioPolicy failed: " + status);
            return;
        }

        // 4) the injector track: the policy's own kind is a virtual source tagged with
        //    the mix address (AOSP: addressForTag(mix) = "addr=" + registration).
        String address = (String) mixClass.getMethod("getRegistration").invoke(mix);
        AudioAttributes.Builder tagBuilder = new AudioAttributes.Builder();
        tagBuilder.setUsage(USAGE_VIRTUAL_SOURCE);
        AudioAttributes.Builder.class.getMethod("addTag", String.class).invoke(tagBuilder, "addr=" + address);

        int min = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(tagBuilder.build())
                .setAudioFormat(format)
                .setBufferSizeInBytes(min > 0 ? min * 4 : SAMPLE_RATE * 4)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            System.err.println("injector AudioTrack could not be initialised");
            return;
        }
        track.play();
        System.err.println("shell injector ready (addr=" + address + "), waiting for pcm");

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
        track.release();
    }

    /** The system context of this (app_process) process. */
    private static Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        return (Context) activityThread.getMethod("getSystemContext").invoke(thread);
    }
}