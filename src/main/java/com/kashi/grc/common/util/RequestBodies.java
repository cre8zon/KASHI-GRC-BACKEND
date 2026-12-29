package com.kashi.grc.common.util;

import com.kashi.grc.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

import java.util.Locale;
import java.util.Map;

/**
 * Reading values out of a raw {@code Map<String, Object>} request body without
 * turning bad input into a server crash.
 *
 * Several endpoints did {@code Long.parseLong(body.get("x").toString())}: a
 * missing key is a NullPointerException, "abc" a NumberFormatException, and
 * both surfaced as HTTP 500 (test report F-02). These helpers answer 422 with
 * the field's name instead.
 */
public final class RequestBodies {

    private RequestBodies() {}

    public static Long requireLong(Map<String, ?> body, String key) {
        Long v = optionalLong(body, key);
        if (v == null) throw missing(key);
        return v;
    }

    public static Long optionalLong(Map<String, ?> body, String key) {
        Object o = body == null ? null : body.get(key);
        if (o == null) return null;
        if (o instanceof Number n) return n.longValue();
        String s = String.valueOf(o).trim();
        if (s.isEmpty() || "null".equals(s)) return null;
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            throw new BusinessException("FIELD_INVALID", "'" + key + "' must be a whole number.", HttpStatus.UNPROCESSABLE_ENTITY);
        }
    }

    public static String requireText(Map<String, ?> body, String key) {
        String v = optionalText(body, key);
        if (v == null) throw missing(key);
        return v;
    }

    public static String optionalText(Map<String, ?> body, String key) {
        Object o = body == null ? null : body.get(key);
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    /** An enum value by name, case-insensitive; 422 naming the allowed values when it is not one. */
    public static <E extends Enum<E>> E requireEnum(String value, Class<E> type, String key) {
        if (value == null || value.isBlank()) throw missing(key);
        E e = parseEnum(value, type, key);
        return e;
    }

    /** As requireEnum, but null / blank gives the fallback. */
    public static <E extends Enum<E>> E enumOr(String value, Class<E> type, String key, E fallback) {
        if (value == null || value.isBlank()) return fallback;
        return parseEnum(value, type, key);
    }

    private static <E extends Enum<E>> E parseEnum(String value, Class<E> type, String key) {
        try {
            return Enum.valueOf(type, value.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            StringBuilder allowed = new StringBuilder();
            for (E c : type.getEnumConstants()) { if (allowed.length() > 0) allowed.append(", "); allowed.append(c.name()); }
            throw new BusinessException("FIELD_INVALID",
                    "'" + value + "' is not a valid " + key + ". Use one of: " + allowed + ".", HttpStatus.UNPROCESSABLE_ENTITY);
        }
    }

    public static BusinessException missing(String key) {
        return new BusinessException("FIELD_REQUIRED", "'" + key + "' is required.", HttpStatus.UNPROCESSABLE_ENTITY);
    }
}
