package com.finmates.admin.monitoring.registry;

/**
 * How a service's liveness is probed by the services dashboard.
 *
 * <ul>
 *   <li>{@link #ACTUATOR} — Spring Boot {@code /actuator/health}, JSON {@code {"status":"UP"}}.</li>
 *   <li>{@link #KEYCLOAK_Q} — Keycloak management port {@code :9000/health/ready}, JSON {@code {"status":"UP"}}.</li>
 *   <li>{@link #REDIS_PING} — TCP PING to redis (lightweight; no full client needed).</li>
 *   <li>{@link #HTTP_OK} — any public page: 2xx = UP, 5xx = DOWN. For services whose actuator is not reachable
 *       through their k8s Service (fm-mcp keeps it on a separate management port).</li>
 *   <li>{@link #NONE} — no remote probe; entry rendered health-only as UNKNOWN.</li>
 * </ul>
 */
public enum HealthType {
    ACTUATOR,
    KEYCLOAK_Q,
    REDIS_PING,
    HTTP_OK,
    NONE
}
