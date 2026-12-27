package com.kashi.grc.vendor.service;

import com.kashi.grc.common.exception.BusinessException;
import org.springframework.http.HttpStatus;

import java.util.Locale;
import java.util.Set;

/**
 * Data processing agreement states, and the default a new vendor gets.
 *
 * A vendor that can see confidential or restricted data needs a DPA (GDPR
 * Art. 28, DPDPA s.8(2)); one that sees only public or internal data usually
 * does not. That is a default, not a ruling — anyone can change it.
 */
public final class VendorDpa {

    private VendorDpa() {}

    public static final Set<String> STATES = Set.of("NOT_REQUIRED", "REQUIRED", "SENT", "SIGNED");

    /** States that still need someone to act: shown as "DPA needed". */
    public static final Set<String> OUTSTANDING = Set.of("REQUIRED", "SENT");

    private static final Set<String> SENSITIVE_ACCESS = Set.of("CONFIDENTIAL", "RESTRICTED");

    public static String defaultFor(String dataAccessLevel) {
        if (dataAccessLevel == null) return null;
        return SENSITIVE_ACCESS.contains(dataAccessLevel.trim().toUpperCase(Locale.ROOT)) ? "REQUIRED" : "NOT_REQUIRED";
    }

    /** Upper-cased and checked; null when blank. */
    public static String normalise(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.trim().toUpperCase(Locale.ROOT).replace(' ', '_');
        if (!STATES.contains(v)) {
            throw new BusinessException("DPA_STATUS_INVALID",
                    "DPA status must be one of NOT_REQUIRED, REQUIRED, SENT or SIGNED", HttpStatus.BAD_REQUEST);
        }
        return v;
    }
}
