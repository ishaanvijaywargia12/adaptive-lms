package com.lms.tenant;

import lombok.extern.slf4j.Slf4j;

@Slf4j
public class TenantContext {

    private static final ThreadLocal<String> currentTenant = new ThreadLocal<>();

    public static String getCurrentTenant() {
        return currentTenant.get();
    }

    public static void setCurrentTenant(String tenant) {
        log.debug("Setting tenant context: {}", tenant);
        currentTenant.set(tenant);
    }

    public static void clear() {
        currentTenant.remove();
    }

    /**
     * Puts back the tenant that was active before a nested {@code setCurrentTenant}.
     * In sync event mode a consumer runs on the request thread, so clearing there would
     * drop the request's own tenant for everything that runs after the event.
     */
    public static void restore(String previousTenant) {
        if (previousTenant == null) {
            clear();
        } else {
            currentTenant.set(previousTenant);
        }
    }
}
