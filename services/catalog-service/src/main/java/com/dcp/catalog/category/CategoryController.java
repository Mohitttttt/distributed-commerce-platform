package com.dcp.catalog.category;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Categories: a small, flat list (public read, ADMIN create). */
@RestController
@RequestMapping("/api/v1/categories")
public class CategoryController {

    private final CategoryService categories;

    public CategoryController(CategoryService categories) {
        this.categories = categories;
    }

    @GetMapping
    public List<CategoryResponse> list() {
        return categories.list().stream().map(CategoryResponse::from).toList();
    }

    @PostMapping
    public ResponseEntity<CategoryResponse> create(@Valid @RequestBody CreateCategoryRequest request) {
        Category created = categories.create(request.name().strip());
        return ResponseEntity.created(URI.create("/api/v1/categories/" + created.id()))
                .body(CategoryResponse.from(created));
    }

    public record CreateCategoryRequest(@NotBlank @Size(max = 100) String name) {
    }

    public record CategoryResponse(UUID id, String name, Instant createdAt) {
        static CategoryResponse from(Category category) {
            return new CategoryResponse(category.id(), category.name(), category.createdAt());
        }
    }
}
