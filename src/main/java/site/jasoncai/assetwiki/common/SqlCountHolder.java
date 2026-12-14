package site.jasoncai.assetwiki.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Thread-scoped SQL execution counter powered by datasource-proxy.
 * Used both in integration tests (asserting O(1) constant SQL count for 1 vs N rows)
 * and in live API responses / Console telemetry.
 */
public final class SqlCountHolder {

    private static final ThreadLocal<CounterState> STATE = ThreadLocal.withInitial(CounterState::new);

    private SqlCountHolder() {
    }

    public static void reset() {
        STATE.set(new CounterState());
    }

    public static void recordQuery(String sql) {
        CounterState state = STATE.get();
        state.count.incrementAndGet();
        if (state.queries.size() < 50 && sql != null) {
            state.queries.add(sql.replaceAll("\\s+", " ").trim());
        }
    }

    public static int getCount() {
        return STATE.get().count.get();
    }

    public static List<String> getQueries() {
        return Collections.unmodifiableList(STATE.get().queries);
    }

    public static void clear() {
        STATE.remove();
    }

    private static final class CounterState {
        private final AtomicInteger count = new AtomicInteger(0);
        private final List<String> queries = new ArrayList<>();
    }
}
