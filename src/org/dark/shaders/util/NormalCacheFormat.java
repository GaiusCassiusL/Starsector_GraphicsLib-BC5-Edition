package org.dark.shaders.util;

import java.util.Locale;

public enum NormalCacheFormat {
    PNG,
    BC5,
    AUTO;

    public static NormalCacheFormat parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("Normal cache format cannot be null");
        }
        return valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
