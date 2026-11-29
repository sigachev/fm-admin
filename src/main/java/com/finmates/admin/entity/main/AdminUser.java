package com.finmates.admin.entity.main;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

/**
 * Read-only mapping of the 'users' table in the finmates (main) DB.
 * Only the fields needed by admin operations are mapped here.
 */
@Entity
@Table(name = "users")
@Getter
@Setter
@NoArgsConstructor
public class AdminUser {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "user_id")
    private Long id;

    @Column(name = "username")
    private String username;

    @Column(name = "email")
    private String email;

    @Column(name = "first_name")
    private String firstName;

    @Column(name = "last_name")
    private String lastName;

    @Column(name = "is_active")
    private Boolean isActive = true;

    /**
     * Mirror of Keycloak's email_verified, written by finmates-main (verify link, UserSyncFilter). Read-only here so an
     * admin save (enable/disable, delete) never overwrites it.
     */
    @Column(name = "email_verified", insertable = false, updatable = false)
    private Boolean emailVerified;

    /** users.last_login (timestamp without time zone, finmates-main). Read-only here; null = never signed in. */
    @Column(name = "last_login", insertable = false, updatable = false)
    private java.time.LocalDateTime lastLogin;

    @Column(name = "keycloak_id")
    private String keycloakId;

    // Read-only profile/security fields owned by finmates-main, shown on the admin user page.
    /** AuthProvider enum name: LOCAL, GOOGLE, KEYCLOAK, ... */
    @Column(name = "provider", insertable = false, updatable = false)
    private String provider;

    @Column(name = "phone_number", insertable = false, updatable = false)
    private String phoneNumber;

    @Column(name = "timezone", insertable = false, updatable = false)
    private String timezone;

    @Column(name = "password_last_changed", insertable = false, updatable = false)
    private java.time.LocalDateTime passwordLastChanged;

    @Column(name = "login_alerts_enabled", insertable = false, updatable = false)
    private Boolean loginAlertsEnabled;

    @Column(name = "deleted_at")
    private OffsetDateTime deletedAt;

    @Column(name = "created_at", updatable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at")
    private OffsetDateTime updatedAt;
}
