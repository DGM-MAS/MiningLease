package com.mas.gov.bt.mas.primary.dto.request;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * One material on a stock lifting permit. Same shape as the stock lifting permit service's
 * StockLiftingMaterialDTO, so the manual-entry screen can send the same payload.
 * For a manual entry the permit is already issued: quantity is the approved quantity.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
public class StockLiftingMaterialDTO {

    private Long id;

    private String typeOfMaterial;

    private BigDecimal requestedQuantity;

    /** Approved quantity. */
    private BigDecimal quantity;

    private String units;

    private BigDecimal quantityUsed;

    private BigDecimal availableQuantityBalance;

    private Long stockLiftingPermitId;
}
