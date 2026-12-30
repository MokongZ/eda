package com.eda.persistence.mybatis;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

/** Seek past hidden records without counting them against the caller's limit. */
final class RecentPage {
    private RecentPage() {}

    static <E,T> List<T> collect(int limit, Function<E,List<E>> fetch,
                                 Function<E,T> convert, Predicate<T> visible) {
        int count = Math.max(1, Math.min(limit, 200));
        List<T> result = new ArrayList<>(count);
        E cursor = null;
        while (result.size() < count) {
            List<E> page = fetch.apply(cursor);
            if (page.isEmpty()) break;
            for (E row : page) {
                T value = convert.apply(row);
                if (visible.test(value)) result.add(value);
                if (result.size() == count) break;
            }
            cursor = page.get(page.size() - 1);
        }
        return List.copyOf(result);
    }
}
