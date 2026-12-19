package com.finmates.admin.service;

import com.finmates.admin.dto.AdminTokenDto;
import com.finmates.admin.dto.UpdateTokenRequest;
import com.finmates.admin.entity.aggregator.AdminAsset;
import com.finmates.admin.repository.aggregator.AdminAssetRepository;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UpdateTokenCoinpaprikaIdTest {

    private final AdminAssetRepository assets = mock(AdminAssetRepository.class);
    private final AdminTokenService service = new AdminTokenService(assets, null, null, null, null);

    private AdminAsset ton() {
        AdminAsset a = new AdminAsset();
        a.setSymbol("TON");
        a.setName("Tokamak Network");
        a.setCoinpaprikaId("ton-tokamak-network");
        a.setDescription("Tokamak Network is a layer 2 platform");
        a.setWebsite("https://tokamak.network");
        when(assets.findBySymbolIgnoreCase("TON")).thenReturn(Optional.of(a));
        when(assets.save(any())).thenAnswer(inv -> inv.getArgument(0));
        return a;
    }

    @Test
    void newCoinIdReplacesTheOldCoinsTexts() {
        AdminAsset a = ton();
        UpdateTokenRequest r = new UpdateTokenRequest();
        r.setCoinpaprikaId("toncoin-the-open-network");
        r.setName("Toncoin");

        AdminTokenDto dto = service.updateToken("TON", r);

        assertThat(dto.getCoinpaprikaId()).isEqualTo("toncoin-the-open-network");
        assertThat(a.getName()).isEqualTo("Toncoin");
        assertThat(a.getDescription()).isNull();
        assertThat(a.getWebsite()).isNull();
    }

    @Test
    void sameIdOrNoIdKeepsEverything() {
        AdminAsset a = ton();
        UpdateTokenRequest r = new UpdateTokenRequest();
        r.setCoinpaprikaId("ton-tokamak-network");
        service.updateToken("TON", r);
        assertThat(a.getDescription()).isNotNull();
    }

    @Test
    void rejectsSomethingThatIsNotAnId() {
        ton();
        UpdateTokenRequest r = new UpdateTokenRequest();
        r.setCoinpaprikaId("https://evil.example/x");
        assertThatThrownBy(() -> service.updateToken("TON", r)).isInstanceOf(ResponseStatusException.class);
    }
}
