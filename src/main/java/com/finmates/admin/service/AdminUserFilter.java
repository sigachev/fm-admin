package com.finmates.admin.service;

import com.finmates.admin.entity.main.AdminUser;
import jakarta.persistence.criteria.Predicate;
import org.springframework.data.jpa.domain.Specification;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Filters for the admin user list. {@code is_active} / {@code email_verified} are nullable for legacy rows; null counts as
 * disabled / not verified, matching
 * how the list renders it. Dates are UTC days, both ends inclusive.
 */
public record AdminUserFilter(String search, Status status, Boolean verified, Boolean signedIn,
                              LocalDate createdFrom, LocalDate createdTo) {

    public enum Status { ACTIVE, DISABLED, DELETED }

    /** Same filter without the status, for the per-status counts. */
    public AdminUserFilter withStatus(Status next) {
        return new AdminUserFilter(search, next, verified, signedIn, createdFrom, createdTo);
    }

    public AdminUserFilter withVerified(Boolean next) {
        return new AdminUserFilter(search, status, next, signedIn, createdFrom, createdTo);
    }

    public Specification<AdminUser> toSpec() {
        return (root, query, cb) -> {
            List<Predicate> p = new ArrayList<>();
            if (search != null && !search.isBlank()) {
                String like = "%" + search.trim().toLowerCase(Locale.ROOT)
                        .replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
                p.add(cb.or(
                        cb.like(cb.lower(root.<String>get("username")), like, '\\'),
                        cb.like(cb.lower(root.<String>get("email")), like, '\\'),
                        cb.like(cb.lower(root.<String>get("firstName")), like, '\\'),
                        cb.like(cb.lower(root.<String>get("lastName")), like, '\\')));
            }
            if (status != null) {
                switch (status) {
                    case DELETED -> p.add(cb.isNotNull(root.get("deletedAt")));
                    case ACTIVE -> {
                        p.add(cb.isNull(root.get("deletedAt")));
                        p.add(cb.isTrue(root.<Boolean>get("isActive")));
                    }
                    case DISABLED -> {
                        p.add(cb.isNull(root.get("deletedAt")));
                        p.add(cb.or(cb.isNull(root.get("isActive")), cb.isFalse(root.<Boolean>get("isActive"))));
                    }
                }
            }
            if (verified != null) {
                // email_verified NULL (legacy rows) counts as not verified.
                p.add(verified ? cb.isTrue(root.<Boolean>get("emailVerified"))
                        : cb.or(cb.isNull(root.get("emailVerified")), cb.isFalse(root.<Boolean>get("emailVerified"))));
            }
            if (signedIn != null) {
                // users.last_login is set by finmates-main on every sign-in; NULL = never signed in.
                p.add(signedIn ? cb.isNotNull(root.get("lastLogin")) : cb.isNull(root.get("lastLogin")));
            }
            if (createdFrom != null) {
                p.add(cb.greaterThanOrEqualTo(root.<OffsetDateTime>get("createdAt"), createdFrom.atStartOfDay().atOffset(ZoneOffset.UTC)));
            }
            if (createdTo != null) {
                p.add(cb.lessThan(root.<OffsetDateTime>get("createdAt"), createdTo.plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC)));
            }
            return cb.and(p.toArray(new Predicate[0]));
        };
    }
}
