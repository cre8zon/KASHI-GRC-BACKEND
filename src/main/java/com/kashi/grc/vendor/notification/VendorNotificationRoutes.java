package com.kashi.grc.vendor.notification;

import com.kashi.grc.notification.spi.NotificationRouteContributor;
import org.springframework.stereotype.Component;

/**
 * Notifications about a VENDOR open that vendor's page — re-assessment
 * reminders and "assessment started / couldn't start" among them. The page
 * carries the action to start the next assessment.
 */
@Component
public class VendorNotificationRoutes implements NotificationRouteContributor {

    @Override
    public boolean supports(String entityType) {
        return "VENDOR".equals(entityType);
    }

    @Override
    public String routeFor(String entityType, Long entityId, String type, Long userId) {
        return entityId == null ? null : "/module/vendor/" + entityId;
    }
}
