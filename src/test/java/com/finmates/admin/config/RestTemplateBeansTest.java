package com.finmates.admin.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Primary;

/**
 * fm-admin has two RestTemplate beans. A class that asks for a plain RestTemplate must get the shared one,
 * whatever its parameter is called (an unqualified one crashed admin-panel on startup once).
 */
class RestTemplateBeansTest {

    @Test
    void theSharedRestTemplateIsTheDefault() throws Exception {
        assertThat(DataSourceConfig.class.getMethod("restTemplate").isAnnotationPresent(Primary.class)).isTrue();
        assertThat(DataSourceConfig.class.getMethod("healthRestTemplate").isAnnotationPresent(Primary.class)).isFalse();
    }
}
