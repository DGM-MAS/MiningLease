package com.mas.gov.bt.mas.primary.repository;

import com.mas.gov.bt.mas.primary.entity.StockLiftingMaterial;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface StockLiftingMaterialRepository extends JpaRepository<StockLiftingMaterial, Long> {

    List<StockLiftingMaterial> findByStockLifting_IdOrderByIdAsc(Long stockLiftingId);
}
