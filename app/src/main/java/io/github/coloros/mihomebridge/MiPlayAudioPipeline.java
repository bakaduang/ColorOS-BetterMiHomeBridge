package io.github.coloros.mihomebridge;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.util.Log;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Privileged SystemUI media audio capture (via ColorOS {@code AudioPolicy} + {@code AudioMix}
 * loopback) and real-time 48 kHz stereo AAC-LC encoding into {@link MiPlayRtspServer}.
 * Always unregisters {@code AudioPolicy} in {@code finally} so phone audio is never left muted.
 */
final class MiPlayAudioPipeline {
    private static final int SAMPLE_RATE = 48000;
    private static final int CHANNELS = 2;
    private static final int BITRATE = 256000;
    private static final int ROUTE_FLAG_LOOP_BACK = 2;
    private static final int RULE_MATCH_ATTRIBUTE_USAGE = 1;
    private static final int PCM_FRAME_SAMPLES = 1024;
    private static final int PCM_FRAME_BYTES = PCM_FRAME_SAMPLES * CHANNELS * 2; // 4096 bytes = 21.33 ms
    private static final long PTS_STEP_90K = 1920L; // 1024 / 48000 * 90000

    interface FrameSink {
        boolean isOpen();
        boolean sendAdtsFrame(byte[] adtsFrame, long pts90k);
    }

    private final Context context;
    private final FrameSink frameSink;
    private final BiConsumer<String, Throwable> failure;
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile Thread worker;
    private volatile AudioRecord activeRecord;
    private volatile Object registeredPolicy;
    private volatile AudioManager audioManager;

    MiPlayAudioPipeline(Context context, FrameSink frameSink, BiConsumer<String, Throwable> failure) {
        this.context = context;
        this.frameSink = frameSink;
        this.failure = failure;
    }

    void start() {
        if (!running.compareAndSet(false, true)) return;
        worker = new Thread(this::runCaptureAndEncode, "MiPlayAudio");
        worker.setDaemon(true);
        worker.start();
    }

    void stop() {
        if (!running.compareAndSet(true, false)) return;
        AudioRecord rec = activeRecord;
        if (rec != null) {
            try { rec.stop(); } catch (RuntimeException ignored) {}
        }
        Thread t = worker;
        if (t != null) t.interrupt();
        unregisterPolicy();
    }

    boolean isRunning() { return running.get(); }

    /** Forwards XiaoAi speaker remote-control notify keys to the active Android MediaController. */
    static void dispatchRemoteKey(Context context, String key, BiConsumer<String, Throwable> failure) {
        if (context == null || key == null) return;
        try {
            MediaController controller = findActiveMediaController(context);
            if (controller == null) return;
            MediaController.TransportControls tc = controller.getTransportControls();
            switch (key) {
                case "key-pause" -> tc.pause();
                case "key-resume" -> tc.play();
                case "key-next" -> tc.skipToNext();
                case "key-prev" -> tc.skipToPrevious();
                case "key-stop", "key-stop-one" -> tc.stop();
                default -> {}
            }
        } catch (RuntimeException error) {
            failure.accept("Failed to forward MiPlay remote key: " + key, error);
        }
    }

    /** Pushes the active phone media track metadata & playback state to the connected speaker. */
    static void syncActiveMediaMetadata(Context context, MiPlayCmdSession session) {
        if (context == null || session == null || !session.isReady()) return;
        try {
            MediaController controller = findActiveMediaController(context);
            if (controller == null) return;
            MediaMetadata meta = controller.getMetadata();
            if (meta != null) {
                String title = meta.getString(MediaMetadata.METADATA_KEY_TITLE);
                String artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST);
                String album = meta.getString(MediaMetadata.METADATA_KEY_ALBUM);
                long duration = meta.getLong(MediaMetadata.METADATA_KEY_DURATION);
                session.setMediaInfo(title, artist, album, duration);
            }
            PlaybackState ps = controller.getPlaybackState();
            if (ps != null) {
                int state = ps.getState() == PlaybackState.STATE_PLAYING ? 2 : 1;
                session.setMediaState(state);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static MediaController findActiveMediaController(Context context) {
        MediaSessionManager msm = context.getSystemService(MediaSessionManager.class);
        if (msm == null) return null;
        List<MediaController> list = msm.getActiveSessions(null);
        if (list == null || list.isEmpty()) return null;
        for (MediaController mc : list) {
            if (BridgeContract.MODULE.equals(mc.getPackageName())) continue;
            PlaybackState ps = mc.getPlaybackState();
            if (ps != null && ps.getState() == PlaybackState.STATE_PLAYING) return mc;
        }
        for (MediaController mc : list) {
            if (!BridgeContract.MODULE.equals(mc.getPackageName())) return mc;
        }
        return list.get(0);
    }

    private void runCaptureAndEncode() {
        AudioRecord record = null;
        MediaCodec encoder = null;
        try {
            audioManager = context.getSystemService(AudioManager.class);
            if (audioManager == null) throw new IllegalStateException("AudioManager unavailable");

            // Build ColorOS-compatible AudioPolicy + AudioMix (ROUTE_FLAG_LOOP_BACK, USAGE_MEDIA, 48kHz stereo PCM16).
            // Matches ColorOS 17 framework.jar (no MIUI-only AudioMix.Builder.setPriority, and no
            // allowPrivilegedPlaybackCapture which AOSP caps at 16 kHz mono for Live Caption).
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBuilder = ruleBuilderClass.getConstructor().newInstance();
            Method addRule = ruleBuilderClass.getMethod("addRule", AudioAttributes.class, int.class);
            AudioAttributes mediaAttr = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .build();
            addRule.invoke(ruleBuilder, mediaAttr, RULE_MATCH_ATTRIBUTE_USAGE);
            AudioAttributes gameAttr = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .build();
            addRule.invoke(ruleBuilder, gameAttr, RULE_MATCH_ATTRIBUTE_USAGE);
            Object mixingRule = ruleBuilderClass.getMethod("build").invoke(ruleBuilder);

            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();

            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Constructor<?> mixBuilderCtor = mixBuilderClass.getConstructor(
                    Class.forName("android.media.audiopolicy.AudioMixingRule"));
            Object mixBuilder = mixBuilderCtor.newInstance(mixingRule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mixBuilder, format);
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mixBuilder, ROUTE_FLAG_LOOP_BACK);
            Object audioMix = mixBuilderClass.getMethod("build").invoke(mixBuilder);

            Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object policyBuilder = policyBuilderClass.getConstructor(Context.class).newInstance(context);
            policyBuilderClass.getMethod("addMix", mixClass).invoke(policyBuilder, audioMix);
            Object policy = policyBuilderClass.getMethod("build").invoke(policyBuilder);

            Method register = AudioManager.class.getMethod("registerAudioPolicy", policyClass);
            int regResult = (Integer) register.invoke(audioManager, policy);
            if (regResult != 0) {
                throw new IllegalStateException("registerAudioPolicy failed with code " + regResult);
            }
            registeredPolicy = policy;

            Method createSink = policyClass.getMethod("createAudioRecordSink", mixClass);
            record = (AudioRecord) createSink.invoke(policy, audioMix);
            if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("createAudioRecordSink returned uninitialized AudioRecord");
            }
            activeRecord = record;

            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat encFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNELS);
            encFormat.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            encFormat.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
            encFormat.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, PCM_FRAME_BYTES * 2);
            encoder.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoder.start();

            record.startRecording();
            byte[] pcm = new byte[PCM_FRAME_BYTES];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long pts90k = 0L;
            long inputPtsUs = 0L;
            long encodedFrames = 0L;
            int windowPeak = 0;

            while (running.get() && frameSink.isOpen()) {
                int read = record.read(pcm, 0, pcm.length, AudioRecord.READ_BLOCKING);
                if (read <= 0) {
                    if (read < 0) break;
                    continue;
                }
                for (int i = 0; i + 1 < read; i += 2) {
                    int sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
                    int abs = sample < 0 ? -sample : sample;
                    if (abs > windowPeak) windowPeak = abs;
                }
                int inIdx = encoder.dequeueInputBuffer(20_000L);
                if (inIdx >= 0) {
                    ByteBuffer inBuf = encoder.getInputBuffer(inIdx);
                    if (inBuf != null) {
                        inBuf.clear();
                        inBuf.put(pcm, 0, read);
                        encoder.queueInputBuffer(inIdx, 0, read, inputPtsUs, 0);
                        inputPtsUs += (read * 1_000_000L) / (SAMPLE_RATE * CHANNELS * 2L);
                    }
                }
                while (running.get() && frameSink.isOpen()) {
                    int outIdx = encoder.dequeueOutputBuffer(info, 0L);
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break;
                    if (outIdx < 0) continue;
                    try {
                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        if (!isConfig && info.size > 2) {
                            ByteBuffer outBuf = encoder.getOutputBuffer(outIdx);
                            if (outBuf != null) {
                                byte[] rawAac = new byte[info.size];
                                outBuf.position(info.offset);
                                outBuf.limit(info.offset + info.size);
                                outBuf.get(rawAac);
                                byte[] adts = MiPlayTsPacketizer.wrapAdts(
                                        rawAac, 0, rawAac.length,
                                        MiPlayTsPacketizer.SAMPLE_RATE_INDEX_48K,
                                        MiPlayTsPacketizer.CHANNEL_CONFIG_STEREO);
                                if (!frameSink.sendAdtsFrame(adts, pts90k)) {
                                    running.set(false);
                                    break;
                                }
                                encodedFrames++;
                                if (encodedFrames == 1 || encodedFrames == 5 || encodedFrames % 50 == 0) {
                                    int headLen = Math.min(12, adts.length);
                                    byte[] head = new byte[headLen];
                                    System.arraycopy(adts, 0, head, 0, headLen);
                                    Log.i("MiPlayAudio", "frames=" + encodedFrames
                                            + " pcmPeak=" + windowPeak
                                            + " adtsLen=" + adts.length
                                            + " head=" + MiPlaySafetyCrypto.toHex(head));
                                    windowPeak = 0;
                                }
                                pts90k += PTS_STEP_90K;
                            }
                        }
                    } finally {
                        encoder.releaseOutputBuffer(outIdx, false);
                    }
                }
            }
        } catch (Throwable error) {
            if (running.get()) {
                failure.accept("MiPlay audio capture pipeline failed", error);
            }
        } finally {
            running.set(false);
            activeRecord = null;
            if (record != null) {
                try { record.stop(); } catch (RuntimeException ignored) {}
                try { record.release(); } catch (RuntimeException ignored) {}
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (RuntimeException ignored) {}
                try { encoder.release(); } catch (RuntimeException ignored) {}
            }
            unregisterPolicy();
        }
    }

    private synchronized void unregisterPolicy() {
        Object policy = registeredPolicy;
        AudioManager am = audioManager;
        registeredPolicy = null;
        if (policy == null || am == null) return;
        try {
            Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Method unreg = AudioManager.class.getMethod("unregisterAudioPolicyAsync", policyClass);
            unreg.invoke(am, policy);
        } catch (Throwable error) {
            try {
                Class<?> policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
                AudioManager.class.getMethod("unregisterAudioPolicy", policyClass).invoke(am, policy);
            } catch (Throwable fallbackError) {
                failure.accept("Failed to unregister MiPlay AudioPolicy", fallbackError);
            }
        }
    }
}
