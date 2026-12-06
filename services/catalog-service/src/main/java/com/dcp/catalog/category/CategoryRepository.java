package com.dcp.catalog.category;

import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface CategoryRepository extends JpaRepository<Category, UUID> {

    @Query("select c from Category c order by lower(c.name)")
    List<Category> findAllOrdered();

    @Query("select count(c) > 0 from Category c where lower(c.name) = lower(?1)")
    boolean existsByNameIgnoreCase(String name);
}
