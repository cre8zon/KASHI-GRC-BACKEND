package com.kashi.grc.vendor.service;

import com.kashi.grc.common.exception.BusinessException;
import com.kashi.grc.usermanagement.domain.User;
import com.kashi.grc.usermanagement.repository.UserRepository;
import com.kashi.grc.vendor.domain.Vendor;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;

/**
 * The vendor's ownership, category, DPA and trust-centre fields — one place
 * that reads them from a request body, checks them and writes them, so the
 * edit form, onboarding and the import agree on what is valid.
 *
 * Partial by design, like the vendor PUT: a key that is absent or blank is
 * left alone. Owners can be cleared by sending 0.
 */
@Service
@RequiredArgsConstructor
public class VendorProfileService {

    private final UserRepository userRepository;

    public void apply(Vendor v, Map<String, Object> body) {
        if (body == null) return;
        String category = text(body.get("category"));
        if (category != null) v.setCategory(category.toUpperCase(Locale.ROOT).replace(' ', '_'));

        if (body.containsKey("businessOwnerId")) v.setBusinessOwnerId(owner(v.getTenantId(), body.get("businessOwnerId"), v.getBusinessOwnerId()));
        if (body.containsKey("securityOwnerId")) v.setSecurityOwnerId(owner(v.getTenantId(), body.get("securityOwnerId"), v.getSecurityOwnerId()));

        String dpa = text(body.get("dpaStatus"));
        if (dpa != null) v.setDpaStatus(VendorDpa.normalise(dpa));
        String signedOn = text(body.get("dpaSignedOn"));
        if (signedOn != null) v.setDpaSignedOn(date(signedOn));
        if ("SIGNED".equals(v.getDpaStatus()) && v.getDpaSignedOn() == null) v.setDpaSignedOn(LocalDate.now());

        String trust = text(body.get("trustCenterUrl"));
        if (trust != null) v.setTrustCenterUrl(url(trust));
    }

    /** Onboarding: defaults the DPA state from the data the vendor will see. */
    public void applyDefaults(Vendor v) {
        if (v.getDpaStatus() == null) v.setDpaStatus(VendorDpa.defaultFor(v.getDataAccessLevel()));
    }

    /** Display name of an owner, or null. */
    public String nameOf(Long userId) {
        if (userId == null) return null;
        return userRepository.findById(userId).map(User::getFullName).orElse(null);
    }

    // ── parsing ───────────────────────────────────────────────────────────

    private Long owner(Long tenantId, Object raw, Long current) {
        if (raw == null) return current;
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return current;
        long id;
        try { id = Long.parseLong(s); } catch (NumberFormatException e) {
            throw new BusinessException("VENDOR_OWNER_INVALID", "Owner must be a user id", HttpStatus.BAD_REQUEST);
        }
        if (id <= 0) return null;                                   // 0 clears the owner
        User u = userRepository.findByIdAndTenantIdAndIsDeletedFalse(id, tenantId)
                .orElseThrow(() -> new BusinessException("VENDOR_OWNER_INVALID",
                        "The owner must be a user of your organisation", HttpStatus.BAD_REQUEST));
        if (u.getVendorId() != null) {
            throw new BusinessException("VENDOR_OWNER_INVALID",
                    "A vendor's own user cannot own the vendor relationship", HttpStatus.BAD_REQUEST);
        }
        return u.getId();
    }

    private static String text(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }

    private static LocalDate date(String s) {
        try {
            return LocalDate.parse(s.length() > 10 ? s.substring(0, 10) : s);
        } catch (DateTimeParseException e) {
            throw new BusinessException("VENDOR_DATE_INVALID", "Dates must be YYYY-MM-DD", HttpStatus.BAD_REQUEST);
        }
    }

    private static String url(String s) {
        String u = s.matches("(?i)^https?://.*") ? s : "https://" + s;
        if (u.length() > 500 || !u.matches("(?i)^https?://[^\\s/$.?#][^\\s]*$")) {
            throw new BusinessException("VENDOR_URL_INVALID", "Trust centre must be a web address", HttpStatus.BAD_REQUEST);
        }
        return u;
    }
}
