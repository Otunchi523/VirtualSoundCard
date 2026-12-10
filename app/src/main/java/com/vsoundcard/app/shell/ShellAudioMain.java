package com.vsoundcard.app.shell;

import android.content.Context;
import android.content.ContextWrapper;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Looper;

import java.io.BufferedOutputStream;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Entry point that is executed with the shell uid (2000), either through Shizuku or
 * straight from a computer with {@code adb shell}.
 *
 * The app launches it with
 * {@code app_process / com.vsoundcard.app.shell.ShellAudioMain <mode> [appUid]}
 * and {@code CLASSPATH} pointing at the app's own APK, so this class is loaded
 * straight out of the installed APK. Because the process runs as shell it holds
 * {@code MODIFY_AUDIO_ROUTING} and {@code CAPTURE_AUDIO_OUTPUT}.
 *
 * Modes:
 *  - {@code capture}: record the system mix to stdout as raw 16 bit PCM.
 *  - {@code inject}:  play raw 16 bit PCM read from stdin into the call uplink.
 *  - {@code injector}: **the virtual microphone**, stdin-driven (used through Shizuku).
 *  - {@code daemon}:  **the virtual microphone as a long-lived daemon** (used from a
 *    computer with {@code adb shell}, no Shizuku needed). It registers the same
 *    injector policy and then listens on {@code 127.0.0.1:19120}; the app connects,
 *    reads one status line and streams the processed PCM into the socket.
 *
 * Why an injector works at all (verified against AOSP 12 sources):
 *  - {@code AudioMixingRule} rules on {@code RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET}
 *    make the mix a {@code MIX_TYPE_RECORDERS} mix, which AOSP describes as
 *    "injects an audio signal into the framework to replace a recording source";
 *  - a mix that is {@code ROUTE_FLAG_LOOP_BACK} without a device becomes an
 *    {@code IN_REMOTE_SUBMIX} input, and every matching recorder is opened on
 *    **that** input profile. Input preemption in
 *    {@code AudioPolicyManager::getInputForDevice} only ever compares inputs that
 *    share a profile, so a recorder on the injected input and our own recorder on a
 *    real microphone do not fight each other — the "microphone is busy" dialog goes
 *    away;
 *  - {@code AudioService.isPolicyRegisterAllowed} requires
 *    {@code MODIFY_AUDIO_ROUTING} for a loop-back-only mix (a MediaProjection token
 *    is only enough for RENDER|LOOPBACK), which is exactly why the shell uid is
 *    needed and why registering from the app itself always returned -1;
 *  - the track that feeds the mix is an ordinary {@code AudioTrack} with
 *    {@code USAGE_VIRTUAL_SOURCE} and the tag {@code "addr=" + registrationId}
 *    ({@code AudioPolicy.addressForTag}). While it plays, matching recordings hear
 *    it; while it is paused they fall back to the phone's own microphone.
 */
public final class ShellAudioMain {

    private static final int SAMPLE_RATE = 48000;

    /** Loopback port of the daemon mode. */
    private static final int DAEMON_PORT = 19120;

    /** AudioAttributes.USAGE_VIRTUAL_SOURCE —— not in the public SDK, but setUsage accepts it. */
    private static final int USAGE_VIRTUAL_SOURCE = 15;

    /** AudioMixingRule.RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET */
    private static final int RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET = 0x1 << 1;

    /** AudioMixingRule.RULE_MATCH_UID */
    private static final int RULE_MATCH_UID = 0x1 << 2;

    /** AudioMixingRule.MIX_ROLE_INJECTOR */
    private static final int MIX_ROLE_INJECTOR = 1;

    /** AudioMix.ROUTE_FLAG_LOOP_BACK —— the shell holds MODIFY_AUDIO_ROUTING, so no projection token is needed. */
    private static final int ROUTE_FLAG_LOOP_BACK = 0x2;

    /** 500 ms of audio: the app writes in bursts and a dry track gives the recordings gaps. */
    private static final int TRACK_BUFFER_MS = 500;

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
                injector(args);
            } else if ("daemon".equals(mode)) {
                daemon(args);
            } else {
                System.err.println("unknown mode: " + mode);
                System.exit(2);
            }
        } catch (Throwable t) {
            System.err.println("shell helper error: " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    // ------------------------------------------------------------------ modes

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

    /** The virtual microphone, PCM from stdin (the Shizuku path). */
    private static void injector(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Context system = systemContext();
        Context context = new ShellContext(system);
        AudioManager audioManager = audioManager(context);
        Injector injector = openInjector(context, audioManager, parseUid(args, 1));

        injector.track.play();
        System.err.println("shell injector ready (addr=" + injector.address
                + ", excludesSelf=" + injector.excludesSelf + "), waiting for pcm");

        InputStream in = System.in;
        byte[] buffer = new byte[8192];
        while (true) {
            int read = in.read(buffer);
            if (read > 0) {
                injector.track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING);
            } else if (read < 0) {
                break;
            }
        }
        pauseInjection(injector.track);
    }

    /**
     * The virtual microphone as a daemon: register the injector once, then serve the
     * app over {@code 127.0.0.1:19120}.
     *
     * Protocol: on connect the daemon writes one UTF-8 line
     * {@code VSC1 status=ok addr=<registration> rate=48000 channels=2 excludesSelf=<0|1>}
     * and then reads raw 16-bit stereo PCM from the socket and plays it into the
     * injection track. Closing the socket pauses the track, so every recording goes
     * back to the phone's own microphone.
     */
    private static void daemon(String[] args) throws Exception {
        Looper.prepareMainLooper();
        Context system = systemContext();
        Context context = new ShellContext(system);
        AudioManager audioManager = audioManager(context);
        Injector injector = openInjector(context, audioManager, parseUid(args, 1));

        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), DAEMON_PORT), 4);
        System.err.println("VSC-DAEMON ready port=" + DAEMON_PORT
                + " addr=" + injector.address
                + " excludesSelf=" + (injector.excludesSelf ? 1 : 0)
                + " uid=" + android.os.Process.myUid());

        Thread accept = new Thread(() -> {
            while (true) {
                try {
                    serve(server.accept(), injector);
                } catch (Throwable t) {
                    System.err.println("VSC-DAEMON accept failed: " + t);
                }
            }
        }, "vsc-daemon-accept");
        accept.setDaemon(true);
        accept.start();

        // Keep the process (and therefore the registered policy) alive.
        Looper.loop();
    }

    private static void serve(Socket client, Injector injector) {
        try (Socket socket = client) {
            socket.setTcpNoDelay(true);
            String line = String.format(Locale.US,
                    "VSC1 status=ok addr=%s rate=%d channels=%d excludesSelf=%d%n",
                    injector.address, SAMPLE_RATE, 2, injector.excludesSelf ? 1 : 0);
            OutputStream out = socket.getOutputStream();
            out.write(line.getBytes(StandardCharsets.UTF_8));
            out.flush();
            System.err.println("VSC-DAEMON client connected: " + socket.getRemoteSocketAddress());

            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[8192];
            injector.track.play();
            while (true) {
                int read = in.read(buffer);
                if (read < 0) {
                    break;
                }
                if (read > 0) {
                    injector.track.write(buffer, 0, read, AudioTrack.WRITE_BLOCKING);
                }
            }
        } catch (Throwable t) {
            System.err.println("VSC-DAEMON client gone: " + t);
        } finally {
            pauseInjection(injector.track);
            System.err.println("VSC-DAEMON injection paused (recordings fall back to the phone mic)");
        }
    }

    private static void pauseInjection(AudioTrack track) {
        try {
            track.pause();
            track.flush();
        } catch (Throwable t) {
            System.err.println("VSC-DAEMON could not pause the injection track: " + t);
        }
    }

    // ------------------------------------------------------------------ injector

    /** The registered policy plus the track that feeds it. */
    private static final class Injector {
        final Object policy;
        final Object mix;
        final String address;
        final boolean excludesSelf;
        final AudioTrack track;

        Injector(Object policy, Object mix, String address, boolean excludesSelf, AudioTrack track) {
            this.policy = policy;
            this.mix = mix;
            this.address = address;
            this.excludesSelf = excludesSelf;
            this.track = track;
        }
    }

    /**
     * Registers the injector policy and creates the track that feeds it.
     *
     * The rules cover every capture preset a live-streaming companion uses
     * (VOICE_COMMUNICATION / MIC / DEFAULT / VOICE_RECOGNITION) but deliberately
     * **not** CAMCORDER: that is the source the app records its own input with while
     * the injector is running, and it must not be replaced by our own output.
     */
    private static Injector openInjector(Context context, AudioManager audioManager, int excludeUid)
            throws Exception {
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
        Method setPreset = presetSetter();
        Method addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes.class, int.class);
        int[] sources = new int[]{
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.DEFAULT,
                MediaRecorder.AudioSource.VOICE_RECOGNITION
        };
        int added = 0;
        for (int source : sources) {
            AudioAttributes.Builder attributes = new AudioAttributes.Builder();
            setPreset.invoke(attributes, source);
            addRule.invoke(ruleBuilder, attributes.build(), RULE_MATCH_ATTRIBUTE_CAPTURE_PRESET);
            added++;
        }
        if (added == 0) {
            throw new IllegalStateException("no capture preset rule could be added");
        }

        // Keep our own app's recordings out of the injection where the framework can
        // tell uids apart on a recorder mix. Older ROMs refuse the rule; the app then
        // records with CAMCORDER instead, which is not in the rule set anyway.
        boolean excludesSelf = false;
        if (excludeUid > 0) {
            try {
                Method excludeMixRule = ruleBuilderClass.getMethod("excludeMixRule", int.class, Object.class);
                excludeMixRule.invoke(ruleBuilder, RULE_MATCH_UID, Integer.valueOf(excludeUid));
                excludesSelf = true;
                System.err.println("injector excludes uid " + excludeUid);
            } catch (Throwable t) {
                System.err.println("injector cannot exclude uid " + excludeUid + ": " + t);
            }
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
            throw new IllegalStateException("registerAudioPolicy failed: " + status
                    + " (needs MODIFY_AUDIO_ROUTING, i.e. the shell uid)");
        }

        // 4) the track that feeds the mix
        String address = (String) mixClass.getMethod("getRegistration").invoke(mix);
        AudioTrack track = createInjectorTrack(context, policy, mix, mixClass, format, address);
        return new Injector(policy, mix, address, excludesSelf, track);
    }

    /**
     * The injection track. Prefer the policy's own {@code createAudioTrackSource}
     * (it is exactly what the framework expects); fall back to an equivalent
     * {@code AudioTrack} built by hand with {@code USAGE_VIRTUAL_SOURCE} and the
     * mix address tag, which is what AOSP itself builds.
     */
    private static AudioTrack createInjectorTrack(Context context, Object policy, Object mix,
                                                  Class<?> mixClass, AudioFormat format, String address) {
        try {
            Method create = policy.getClass().getMethod("createAudioTrackSource", mixClass);
            AudioTrack track = (AudioTrack) create.invoke(policy, mix);
            if (track != null && track.getState() == AudioTrack.STATE_INITIALIZED) {
                System.err.println("injector track: policy createAudioTrackSource");
                return track;
            }
            if (track != null) {
                track.release();
            }
            System.err.println("injector track: createAudioTrackSource refused, building our own");
        } catch (Throwable t) {
            System.err.println("injector track: createAudioTrackSource unavailable (" + t + "), building our own");
        }

        try {
            AudioAttributes.Builder attributes = new AudioAttributes.Builder();
            attributes.setUsage(USAGE_VIRTUAL_SOURCE);
            AudioAttributes.Builder.class.getMethod("addTag", String.class).invoke(attributes, "addr=" + address);

            int bufferBytes = TRACK_BUFFER_MS * SAMPLE_RATE * 2 * 2 / 1000;
            AudioTrack.Builder builder = new AudioTrack.Builder()
                    .setAudioAttributes(attributes.build())
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufferBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    AudioTrack.Builder.class.getMethod("setContext", Context.class).invoke(builder, context);
                } catch (Throwable ignored) {
                    // optional: without it the track is attributed to the process default
                }
            }
            AudioTrack track = builder.build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                throw new IllegalStateException("hand-built injection track not initialized");
            }
            System.err.println("injector track: built by hand (USAGE_VIRTUAL_SOURCE, addr=" + address + ")");
            return track;
        } catch (Throwable t) {
            throw new IllegalStateException("cannot create the injection track: " + t, t);
        }
    }

    private static Method presetSetter() throws Exception {
        try {
            // Accepts the privileged presets too; identical for the ones we use.
            return AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", int.class);
        } catch (NoSuchMethodException e) {
            return AudioAttributes.Builder.class.getMethod("setCapturePreset", int.class);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int parseUid(String[] args, int index) {
        if (args.length <= index) {
            return -1;
        }
        try {
            return Integer.parseInt(args[index]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** An AudioManager that speaks for the shell, as the uid holding MODIFY_AUDIO_ROUTING. */
    private static AudioManager audioManager(Context context) {
        try {
            return AudioManager.class.getConstructor(Context.class).newInstance(context);
        } catch (Throwable t) {
            return (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        }
    }

    /** The system context of this (app_process) process. */
    private static Context systemContext() throws Exception {
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("systemMain").invoke(null);
        return (Context) activityThread.getMethod("getSystemContext").invoke(thread);
    }

    /**
     * A context that says "the shell", so what this process records or plays is
     * attributed to {@code com.android.shell} (uid 2000) and not to "android".
     */
    private static final class ShellContext extends ContextWrapper {
        private static final String SHELL_PACKAGE = "com.android.shell";

        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }
}
