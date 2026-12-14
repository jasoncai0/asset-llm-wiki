package site.jasoncai.assetwiki.common;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 基于 datasource-proxy 的线程级 SQL 计数器。
 * 集成测试用它断言 1 行与 N 行数据执行相同条数的 SQL（O(1) 红线）；
 * API 响应与控制台也用它展示本次请求的 SQL 数。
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
