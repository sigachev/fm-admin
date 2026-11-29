package com.finmates.admin.dto;

import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.LocalDateTime;

/** Detail view: the list fields plus profile and security fields from finmates-main's users row. */
@Getter
@Setter
@NoArgsConstructor
public class AdminUserDetailDto extends AdminUserDto {
    private String provider;
    private String phoneNumber;
    private String timezone;
    private LocalDateTime passwordLastChanged;
    private Boolean loginAlertsEnabled;
}
