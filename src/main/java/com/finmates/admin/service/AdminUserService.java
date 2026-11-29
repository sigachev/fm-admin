package com.finmates.admin.service;

import com.finmates.admin.dto.AdminUserDetailDto;
import com.finmates.admin.dto.AdminUserDto;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class AdminUserService {

    private final AdminUserRepository userRepository;

    private static final Set<String> SORTABLE = Set.of("id", "username", "email", "createdAt");
    private static final Sort DEFAULT_SORT = Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id"));

    public Page<AdminUserDto> listUsers(AdminUserFilter filter, Pageable pageable) {
        return userRepository.findAll(filter.toSpec(), safeSort(pageable)).map(this::toDto);
    }

    /**
     * Per-status counts for the current search, date range and verified filter (the status filter itself is ignored),
     * plus verified/unverified counts for the same search and date range.
     */
    public Map<String, Long> countUsers(AdminUserFilter filter) {
        Map<String, Long> counts = new LinkedHashMap<>();
        counts.put("all", userRepository.count(filter.withStatus(null).toSpec()));
        for (AdminUserFilter.Status s : AdminUserFilter.Status.values()) {
            counts.put(s.name().toLowerCase(Locale.ROOT), userRepository.count(filter.withStatus(s).toSpec()));
        }
        AdminUserFilter anyStatus = filter.withStatus(null);
        counts.put("verified", userRepository.count(anyStatus.withVerified(true).toSpec()));
        counts.put("unverified", userRepository.count(anyStatus.withVerified(false).toSpec()));
        return counts;
    }

    /** Only whitelisted properties; an unknown sort key would be a 500. Default: newest first. */
    static Pageable safeSort(Pageable pageable) {
        Sort sort = Sort.by(pageable.getSort().stream()
                .filter(o -> SORTABLE.contains(o.getProperty()))
                .toList());
        return PageRequest.of(pageable.getPageNumber(), Math.min(pageable.getPageSize(), 100),
                sort.isSorted() ? sort.and(Sort.by(Sort.Direction.DESC, "id")) : DEFAULT_SORT);
    }

    public AdminUserDetailDto getUser(Long id) {
        AdminUser user = userRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found: " + id));

        AdminUserDetailDto dto = new AdminUserDetailDto();
        copyFields(user, dto);
        return dto;
    }

    @Transactional("mainTransactionManager")
    public AdminUserDto toggleEnabled(Long id, boolean enabled) {
        AdminUser user = userRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found: " + id));
        user.setIsActive(enabled);
        user.setUpdatedAt(OffsetDateTime.now());
        return toDto(userRepository.save(user));
    }

    @Transactional("mainTransactionManager")
    public void deleteUser(Long id) {
        AdminUser user = userRepository.findById(id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "User not found: " + id));
        user.setDeletedAt(OffsetDateTime.now());
        user.setIsActive(false);
        user.setUpdatedAt(OffsetDateTime.now());
        userRepository.save(user);
        log.info("Admin soft-deleted user id={} username={}", id, user.getUsername());
    }

    // ── Mapper ────────────────────────────────────────────────────────────────

    private AdminUserDto toDto(AdminUser u) {
        AdminUserDto dto = new AdminUserDto();
        copyFields(u, dto);
        return dto;
    }

    private void copyFields(AdminUser u, AdminUserDto dto) {
        dto.setId(u.getId());
        dto.setUsername(u.getUsername());
        dto.setEmail(u.getEmail());
        dto.setFirstName(u.getFirstName());
        dto.setLastName(u.getLastName());
        dto.setKeycloakId(u.getKeycloakId());
        dto.setEnabled(u.getIsActive() != null ? u.getIsActive() : false);
        dto.setEmailVerified(Boolean.TRUE.equals(u.getEmailVerified()));
        dto.setDeletedAt(u.getDeletedAt());
        dto.setCreatedAt(u.getCreatedAt());
        dto.setUpdatedAt(u.getUpdatedAt());
    }
}
