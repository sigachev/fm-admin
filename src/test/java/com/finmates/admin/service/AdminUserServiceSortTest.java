package com.finmates.admin.service;

import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;

import static org.assertj.core.api.Assertions.assertThat;

class AdminUserServiceSortTest {

    @Test
    void defaultsToNewestFirst() {
        Pageable p = AdminUserService.safeSort(PageRequest.of(2, 20));
        assertThat(p.getPageNumber()).isEqualTo(2);
        assertThat(p.getSort().getOrderFor("createdAt").getDirection()).isEqualTo(Sort.Direction.DESC);
    }

    @Test
    void dropsUnknownSortKeysAndCapsPageSize() {
        Pageable p = AdminUserService.safeSort(PageRequest.of(0, 5000,
                Sort.by("password").and(Sort.by(Sort.Direction.ASC, "username"))));
        assertThat(p.getPageSize()).isEqualTo(100);
        assertThat(p.getSort().getOrderFor("password")).isNull();
        assertThat(p.getSort().getOrderFor("username").getDirection()).isEqualTo(Sort.Direction.ASC);
        assertThat(p.getSort().getOrderFor("id")).isNotNull(); // stable tie-break
    }
}
