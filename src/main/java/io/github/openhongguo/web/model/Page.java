package io.github.openhongguo.web.model;

import java.util.List;

public record Page<T>(
        List<T> items,
        String cursor,
        boolean hasMore
) {
    public static <T> Page<T> empty() {
        return new Page<>(List.of(), "", false);
    }
}
