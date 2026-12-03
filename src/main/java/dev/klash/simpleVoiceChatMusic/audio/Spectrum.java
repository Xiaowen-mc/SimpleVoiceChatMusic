package dev.klash.simpleVoiceChatMusic.audio;

import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 简易频谱：把每 20ms 的 PCM 帧按时间分成若干段取能量，供网页展示。
 */
public final class Spectrum {

    public static final int BANDS = 16;
    private static final Map<String, float[]> VALUES = new ConcurrentHashMap<>();

    private Spectrum() {
    }

    public static void update(String key, byte[] pcm) {
        if (key == null || pcm == null || pcm.length < BANDS * 4) {
            return;
        }

        int samples = pcm.length / 2;
        int per = samples / BANDS;
        float[] bands = new float[BANDS];

        for (int b = 0; b < BANDS; b++) {
            long sum = 0;
            int start = b * per;

            for (int i = 0; i < per; i++) {
                int idx = (start + i) * 2;
                short s = (short) ((pcm[idx] & 0xFF) | (pcm[idx + 1] << 8));
                sum += Math.abs(s);
            }

            bands[b] = (float) sum / Math.max(1, per) / 32768f;
        }

        float max = 0.0001f;

        for (float band : bands) {
            max = Math.max(max, band);
        }

        float[] old = VALUES.get(key);

        // 静音帧：缓慢衰减，避免整排瞬间归零造成闪烁
        if (max < 0.003f) {
            if (old != null) {
                for (int i = 0; i < BANDS; i++) {
                    old[i] *= 0.85f;
                }

                VALUES.put(key, old);
            }

            return;
        }

        float loudness = Math.min(1f, max * 5f);

        for (int i = 0; i < BANDS; i++) {
            float ratio = bands[i] / max;
            bands[i] = Math.min(1f, (float) Math.pow(ratio, 0.75) * loudness);
        }

        if (old != null) {
            for (int i = 0; i < BANDS; i++) {
                // 新值为主，旧值做短暂保持，消除帧间抖动
                bands[i] = Math.max(bands[i], old[i] * 0.55f);
            }
        }

        VALUES.put(key, bands);
    }

    public static float[] get(String key) {
        float[] values = key == null ? null : VALUES.get(key);
        return values == null ? new float[BANDS] : Arrays.copyOf(values, BANDS);
    }

    public static void clear(String key) {
        if (key != null) {
            VALUES.remove(key);
        }
    }
}
