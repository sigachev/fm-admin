package com.finmates.admin.dto;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Request body for updating a token's metadata.
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class UpdateTokenRequest {
    private String name;
    private Integer rank;
    private String logoUrl;
    private String description;
    private String website;
    private String twitter;
    private String whitepaper;
    /**
     * CoinPaprika coin id ("toncoin-the-open-network"). Pins which coin this token is: the aggregator's metadata run and
     * its reference price check use it instead of guessing by ticker. Changing it clears the description and links
     * (they described the old coin) unless the same request sets them.
     */
    private String coinpaprikaId;
}
