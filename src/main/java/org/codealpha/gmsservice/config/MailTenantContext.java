package org.codealpha.gmsservice.config;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.task.TaskDecorator;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Carries the tenant (X-TENANT-CODE of the request that queued the work) onto @Async threads, so
 * CommonEmailService can apply spring.send-mail-tenants. The async thread cannot read the request itself.
 */
public final class MailTenantContext {

    private static final ThreadLocal<String> TENANT = new ThreadLocal<>();

    private MailTenantContext() {
    }

    /** Tenant of the current thread: the request's header, or the tenant handed to this async thread. */
    public static String currentTenant() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            String header = request.getHeader("X-TENANT-CODE");
            if (header != null && !header.isBlank()) {
                return header;
            }
        }
        return TENANT.get();
    }

    /** Captures the tenant when a task is queued and makes it current while the task runs. */
    public static TaskDecorator taskDecorator() {
        return task -> {
            String tenant = currentTenant();
            return () -> {
                TENANT.set(tenant);
                try {
                    task.run();
                } finally {
                    TENANT.remove();
                }
            };
        };
    }
}
