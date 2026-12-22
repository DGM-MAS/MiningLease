package com.mas.gov.bt.mas.primary.entity;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.math.BigDecimal;

/**
 * Materials of a stock lifting permit. mas_db.t_stock_lifting_material is owned by the
 * stock lifting permit service; this mapping mirrors it so manual entries write the same rows.
 */
@Entity
@Table(name = "t_stock_lifting_material", schema = "mas_db")
@Getter
@Setter
public class StockLiftingMaterial {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "stock_lifting_id", nullable = false)
    private StockLiftingApplication stockLifting;

    @Column(name = "type_of_material", nullable = false)
    private String typeOfMaterial;

    @Column(name = "requested_quantity", precision = 15, scale = 3)
    private BigDecimal requestedQuantity;

    /** Approved quantity. */
    @Column(name = "quantity", precision = 15, scale = 3)
    private BigDecimal quantity;

    @Column(name = "units", nullable = false)
    private String units = "MT";

    @Column(name = "quantity_used", precision = 15, scale = 3)
    private BigDecimal quantityUsed = BigDecimal.ZERO;

    @Column(name = "available_quantity_balance", precision = 15, scale = 3)
    private BigDecimal availableQuantityBalance;
}
