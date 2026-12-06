package com.dcp.catalog.product;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.util.UUID;

/** Request bodies of the admin product endpoints (§4.3). */
public final class ProductRequests {

    static final String SKU_PATTERN = "^[A-Z0-9][A-Z0-9-]{2,63}$";
    static final String CURRENCY_PATTERN = "^[A-Z]{3}$";

    private ProductRequests() {
    }

    public record CreateProductRequest(
            @NotBlank @Pattern(regexp = SKU_PATTERN, message = "must be 3-64 upper-case letters, digits or '-'") String sku,
            @NotBlank @Size(max = 200) String name,
            @Size(max = 4000) String description,
            @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal price,
            @NotNull @Pattern(regexp = CURRENCY_PATTERN, message = "must be an ISO 4217 code") String currency,
            UUID categoryId,
            ProductStatus status) {
    }

    /** PUT: every mutable field; {@code status} is DRAFT or ACTIVE (archive with DELETE). */
    public record ReplaceProductRequest(
            @NotBlank @Size(max = 200) String name,
            @Size(max = 4000) String description,
            @NotNull @DecimalMin("0.01") @Digits(integer = 10, fraction = 2) BigDecimal price,
            @NotNull @Pattern(regexp = CURRENCY_PATTERN, message = "must be an ISO 4217 code") String currency,
            UUID categoryId,
            @NotNull ProductStatus status) {

        static ReplaceProductRequest of(ProductView view) {
            return new ReplaceProductRequest(view.name(), view.description(), view.price(), view.currency(),
                    view.categoryId(), view.status());
        }
    }
}
