package com.mas.gov.bt.mas.primary.repository;

import com.mas.gov.bt.mas.primary.entity.GewogLookup;
import jakarta.validation.constraints.Size;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import java.util.Optional;

@Repository
public interface GewogLookupRepository extends JpaRepository<GewogLookup, Integer> {
    Optional<Object> findByGewogId(@Size(max = 100, message = "Gewog must not exceed 100 characters") String gewog);

    Optional<GewogLookup> findByGewogSerialNo(Integer i);

    GewogLookup findByGewogName(String gewog);

    // Case/whitespace-insensitive and list-returning: gewog names aren't unique in
    // t_gewog_lookup (e.g. 20 "Unknown" rows), so callers handle 0..n matches.
    @org.springframework.data.jpa.repository.Query(
            "select g from GewogLookup g where lower(trim(g.gewogName)) = lower(trim(:name))")
    java.util.List<GewogLookup> findAllByGewogNameNormalized(
            @org.springframework.data.repository.query.Param("name") String name);
}
