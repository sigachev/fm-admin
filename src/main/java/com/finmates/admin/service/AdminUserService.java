package com.finmates.admin.service;

import com.finmates.admin.dto.AdminUserDetailDto;
import com.finmates.admin.dto.AdminUserDto;
import com.finmates.admin.entity.main.AdminUser;
import com.finmates.admin.repository.main.AdminUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Slf4j
@Service
@RequiredArgsConstructor
public class AdminUserService {

    private final AdminUserRepository userRepository;
    private final com.finmates.admin.client.FmSocialClient fmSocialClient;

    static final int PROFILE_BATCH = 500;

    private static final Set<String> SORTABLE = Set.of("id", "username", "email", "createdAt");
    private static final Sort DEFAULT_SORT = Sort.by(Sort.Direction.DESC, "createdAt").and(Sort.by(Sort.Direction.DESC, "id"));

    public Page<AdminUserDto> listUsers(AdminUserFilter filter, Pageable pageable) {
        return listUsers(filter, null, pageable);
    }

    /**
     * {@code likelyBot} (true/false) is a heuristic (BotDetector), not a column, so it is applied in memory over every
     * row matching the other filters and then paged. Fine for thousands of users; move it to a stored score if the
     * users table grows past ~50k.
     */
    public Page<AdminUserDto> listUsers(AdminUserFilter filter, Boolean likelyBot, Pageable pageable) {
        Pageable safe = safeSort(pageable);
        if (likelyBot == null) {
            return userRepository.findAll(filter.toSpec(), safe).map(this::toDto);
        }
        List<AdminUserDto> matching = userRepository.findAll(filter.toSpec(), safe.getSort()).stream()
                .map(this::toDto)
                .filter(d -> d.isLikelyBot() == likelyBot)
                .toList();
        int from = (int) Math.min(safe.getOffset(), matching.size());
        int to = Math.min(from + safe.getPageSize(), matching.size());
        return new PageImpl<>(matching.subList(from, to), safe, matching.size());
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
        counts.put("likelyBots", userRepository.findAll(anyStatus.toSpec()).stream()
                .filter(u -> bot(u).likelyBot()).count());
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
        dto.setProvider(user.getProvider());
        dto.setPhoneNumber(user.getPhoneNumber());
        dto.setTimezone(user.getTimezone());
        dto.setPasswordLastChanged(user.getPasswordLastChanged());
        dto.setLoginAlertsEnabled(user.getLoginAlertsEnabled());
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

    /**
     * Creates the fm-social profile for every user that is not deleted and has none yet (users who signed up before
     * finmates-main created profiles at sign-up and never signed in). Safe to run again.
     */
    public Map<String, Integer> backfillSocialProfiles() {
        List<AdminUser> live = userRepository.findAll().stream().filter(u -> u.getDeletedAt() == null).toList();
        List<Map<String, Object>> entries = live.stream()
                .filter(u -> Boolean.TRUE.equals(u.getEmailVerified())) // unverified get one when they verify
                .map(u -> Map.<String, Object>of("userId", u.getId(),
                        "displayName", displayName(u.getFirstName(), u.getLastName(), u.getUsername())))
                .toList();
        int created = 0;
        for (int i = 0; i < entries.size(); i += PROFILE_BATCH) {
            created += fmSocialClient.provisionProfiles(entries.subList(i, Math.min(i + PROFILE_BATCH, entries.size())));
        }
        log.info("Social profile backfill: {} users checked, {} profiles created", entries.size(), created);
        return Map.of("checked", entries.size(), "created", created, "skippedUnverified", live.size() - entries.size());
    }

    /** Same rule as finmates-main's FmSocialClient.displayNameFor: "First Last", else the username. */
    static String displayName(String firstName, String lastName, String username) {
        String full = ((firstName == null ? "" : firstName.trim()) + " " + (lastName == null ? "" : lastName.trim())).trim();
        if (full.isEmpty() || full.equals("User")) return username == null ? "" : username;
        return full;
    }

    // ── Mapper ────────────────────────────────────────────────────────────────

    private static BotDetector.Result bot(AdminUser u) {
        return BotDetector.evaluate(u.getUsername(), u.getFirstName(), u.getLastName(), u.getEmail(), u.getEmailVerified(),
                u.getLastLogin());
    }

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
        dto.setLastLogin(u.getLastLogin());
        BotDetector.Result bot = bot(u);
        dto.setBotScore(bot.score());
        dto.setLikelyBot(bot.likelyBot());
        dto.setBotReasons(bot.reasons());
        dto.setDeletedAt(u.getDeletedAt());
        dto.setCreatedAt(u.getCreatedAt());
        dto.setUpdatedAt(u.getUpdatedAt());
    }
}
