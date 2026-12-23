package site.jasoncai.assetwiki.service;

import org.springframework.stereotype.Component;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * 轻量确定性本地语义向量编码器（128 维 float32 little-endian）：
 * 基于归一化字符 2-gram / 3-gram 与词项哈希投影并做 L2 归一化，
 * 在离线/无外部 Embedding API 环境下完整驱动 V4 asset_embedding 向量通道。
 */
@Component
public class LocalEmbeddingService {

    public static final String MODEL_NAME = "local-ngram-hash-128";
    public static final int DIM = 128;

    public float[] embed(String text) {
        float[] vec = new float[DIM];
        if (text == null || text.isBlank()) {
            return vec;
        }
        String norm = AliasNormalizer.normalize(text);
        if (norm.isEmpty()) {
            norm = text.trim().toLowerCase();
        }
        String compact = norm.replace(" ", "");
        // 字符 2-gram 与 3-gram 特征
        for (int i = 0; i + 2 <= compact.length(); i++) {
            addFeature(vec, compact.substring(i, i + 2), 1.0f);
        }
        for (int i = 0; i + 3 <= compact.length(); i++) {
            addFeature(vec, compact.substring(i, i + 3), 1.5f);
        }
        // 词项特征
        for (String token : norm.split(" ")) {
            if (token.length() >= 2) {
                addFeature(vec, "w:" + token, 2.0f);
            }
        }
        normalizeL2(vec);
        return vec;
    }

    public byte[] toBytes(float[] vec) {
        ByteBuffer buf = ByteBuffer.allocate(vec.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float v : vec) {
            buf.putFloat(v);
        }
        return buf.array();
    }

    public float[] fromBytes(byte[] bytes) {
        if (bytes == null || bytes.length < 4) {
            return new float[DIM];
        }
        int len = bytes.length / 4;
        float[] vec = new float[len];
        ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < len; i++) {
            vec[i] = buf.getFloat();
        }
        return vec;
    }

    public double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
        }
        return Math.max(0.0, Math.min(1.0, dot));
    }

    private static void addFeature(float[] vec, String feature, float weight) {
        int h = feature.hashCode();
        int idx = Math.floorMod(h, DIM);
        float sign = ((h >>> 16) & 1) == 0 ? 1.0f : -1.0f;
        vec[idx] += sign * weight;
    }

    private static void normalizeL2(float[] vec) {
        double sumSq = 0.0;
        for (float v : vec) {
            sumSq += (double) v * v;
        }
        if (sumSq <= 1e-12) {
            return;
        }
        float invNorm = (float) (1.0 / Math.sqrt(sumSq));
        for (int i = 0; i < vec.length; i++) {
            vec[i] *= invNorm;
        }
    }
}
