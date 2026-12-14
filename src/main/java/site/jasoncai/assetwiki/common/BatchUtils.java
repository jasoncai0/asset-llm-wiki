package site.jasoncai.assetwiki.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class BatchUtils {

    public static final int DEFAULT_BATCH_SIZE = 500;

    private BatchUtils() {
    }

    public static <T> List<List<T>> partition(List<T> items, int chunkSize) {
        if (items == null || items.isEmpty()) {
            return Collections.emptyList();
        }
        int step = chunkSize <= 0 ? DEFAULT_BATCH_SIZE : Math.min(chunkSize, 1000);
        List<List<T>> result = new ArrayList<>((items.size() + step - 1) / step);
        for (int i = 0; i < items.size(); i += step) {
            result.add(items.subList(i, Math.min(items.size(), i + step)));
        }
        return result;
    }

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int cjkCount = 0;
        int asciiCount = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c > 127) {
                cjkCount++;
            } else {
                asciiCount++;
            }
        }
        return Math.max(1, (int) Math.ceil(cjkCount * 0.7 + asciiCount * 0.28));
    }
}
