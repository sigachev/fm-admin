package com.finmates.admin.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.OffsetDateTime;

@Getter
@Setter
@NoArgsConstructor
public class AdminUserDto {

    private Long id;
    private String username;
    private String email;
    private String firstName;
    private String lastName;
    private String keycloakId;
    @JsonProperty("isActive")
    private boolean enabled;
    @JsonProperty("emailVerified")
    private boolean emailVerified;
    private java.time.LocalDateTime lastLogin;
    /** Heuristic, see BotDetector: points per signal, likelyBot from BotDetector.LIKELY_BOT. */
    private int botScore;
    private boolean likelyBot;
    private java.util.List<String> botReasons;
    private OffsetDateTime deletedAt;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
