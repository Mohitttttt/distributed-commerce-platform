package com.dcp.catalog.category;

import com.dcp.web.error.ApiException;
import com.dcp.web.id.UuidV7;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class CategoryService {

    private final CategoryRepository repository;
    private final Clock clock;

    public CategoryService(CategoryRepository repository, Clock clock) {
        this.repository = repository;
        this.clock = clock;
    }

    @Transactional(readOnly = true)
    public List<Category> list() {
        return repository.findAllOrdered();
    }

    @Transactional
    public Category create(String name) {
        if (repository.existsByNameIgnoreCase(name)) {
            throw conflict(name);
        }
        try {
            return repository.saveAndFlush(new Category(UuidV7.generate(clock), name, clock.instant()));
        } catch (DataIntegrityViolationException e) {
            throw conflict(name);
        }
    }

    @Transactional(readOnly = true)
    public boolean exists(UUID id) {
        return repository.existsById(id);
    }

    private static ApiException conflict(String name) {
        return new ApiException(HttpStatus.CONFLICT, "category-exists", "Category already exists",
                "A category named '" + name + "' already exists.");
    }
}
