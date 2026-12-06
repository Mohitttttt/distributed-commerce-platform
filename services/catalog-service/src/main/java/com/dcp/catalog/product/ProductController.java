package com.dcp.catalog.product;

import com.dcp.web.error.ApiException;
import com.dcp.web.security.DcpAuthorization;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.Validator;
import java.math.BigDecimal;
import java.net.URI;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

/**
 * Product API (PROJECT_SPEC.md §4.3, §11). Updates use optimistic concurrency: responses carry the
 * product's {@code ETag}, PUT and PATCH require it in {@code If-Match} (428 if missing, 412 if stale).
 */
@RestController
@RequestMapping("/api/v1/products")
public class ProductController {

    private static final Set<String> PATCHABLE = Set.of("name", "description", "price", "currency", "categoryId",
            "status");

    private final ProductService products;
    private final DcpAuthorization authorization;
    private final Validator validator;

    public ProductController(ProductService products, DcpAuthorization authorization, Validator validator) {
        this.products = products;
        this.authorization = authorization;
        this.validator = validator;
    }

    @GetMapping
    public PageResponse<ProductView> list(@RequestParam(name = "q", required = false) String text,
                                          @RequestParam(required = false) UUID categoryId,
                                          @RequestParam(required = false) BigDecimal minPrice,
                                          @RequestParam(required = false) BigDecimal maxPrice,
                                          @RequestParam(required = false) ProductStatus status,
                                          @RequestParam(required = false) Integer page,
                                          @RequestParam(required = false) Integer size,
                                          @RequestParam(required = false) String sort) {
        return products.list(ProductQuery.parse(text, categoryId, minPrice, maxPrice, status, page, size, sort),
                isAdmin());
    }

    @GetMapping("/{id}")
    public ResponseEntity<ProductView> get(@PathVariable UUID id) {
        return withEtag(ResponseEntity.ok(), products.get(id, isAdmin()));
    }

    @PostMapping
    public ResponseEntity<ProductView> create(@Valid @RequestBody ProductRequests.CreateProductRequest request) {
        ProductView created = products.create(request);
        return withEtag(ResponseEntity.created(URI.create("/api/v1/products/" + created.id())), created);
    }

    @PutMapping("/{id}")
    public ResponseEntity<ProductView> replace(@PathVariable UUID id,
                                               @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
                                               @Valid @RequestBody ProductRequests.ReplaceProductRequest request) {
        return withEtag(ResponseEntity.ok(), products.replace(id, ifMatch, request));
    }

    /** JSON merge patch (RFC 7396) over the mutable fields; absent fields keep their value, null clears. */
    @PatchMapping(path = "/{id}", consumes = {"application/merge-patch+json", "application/json"})
    public ResponseEntity<ProductView> patch(@PathVariable UUID id,
                                             @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch,
                                             @RequestBody JsonNode patch) {
        if (!patch.isObject()) {
            throw badPatch("The patch must be a JSON object.");
        }
        ProductRequests.ReplaceProductRequest merged = merge(products.get(id, true), patch);
        Set<ConstraintViolation<ProductRequests.ReplaceProductRequest>> violations = validator.validate(merged);
        if (!violations.isEmpty()) {
            throw new ConstraintViolationException(violations);
        }
        return withEtag(ResponseEntity.ok(), products.replace(id, ifMatch, merged));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> archive(@PathVariable UUID id,
                                        @RequestHeader(name = HttpHeaders.IF_MATCH, required = false) String ifMatch) {
        ProductView archived = products.archive(id, ifMatch);
        return ResponseEntity.noContent().eTag(archived.etag()).build();
    }

    private static ProductRequests.ReplaceProductRequest merge(ProductView current, JsonNode patch) {
        ProductRequests.ReplaceProductRequest base = ProductRequests.ReplaceProductRequest.of(current);
        String name = base.name();
        String description = base.description();
        BigDecimal price = base.price();
        String currency = base.currency();
        UUID categoryId = base.categoryId();
        ProductStatus status = base.status();
        Iterator<Map.Entry<String, JsonNode>> fields = patch.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            JsonNode value = field.getValue();
            boolean isNull = value.isNull();
            switch (field.getKey()) {
                case "name" -> name = isNull ? null : text(value, "name");
                case "description" -> description = isNull ? null : text(value, "description");
                case "price" -> {
                    if (!isNull && !value.isNumber()) {
                        throw badPatch("price must be a number.");
                    }
                    price = isNull ? null : value.decimalValue();
                }
                case "currency" -> currency = isNull ? null : text(value, "currency");
                case "categoryId" -> categoryId = isNull ? null : uuid(value);
                case "status" -> status = isNull ? null : status(value);
                default -> throw badPatch("Unknown or immutable field '" + field.getKey() + "'; patchable fields are "
                        + PATCHABLE.stream().sorted().toList() + ".");
            }
        }
        return new ProductRequests.ReplaceProductRequest(name, description, price, currency, categoryId, status);
    }

    private static String text(JsonNode value, String field) {
        if (!value.isString()) {
            throw badPatch(field + " must be a string.");
        }
        return value.asString();
    }

    private static UUID uuid(JsonNode value) {
        try {
            return UUID.fromString(text(value, "categoryId"));
        } catch (IllegalArgumentException e) {
            throw badPatch("categoryId must be a UUID.");
        }
    }

    private static ProductStatus status(JsonNode value) {
        try {
            return ProductStatus.valueOf(text(value, "status"));
        } catch (IllegalArgumentException e) {
            throw badPatch("status must be DRAFT or ACTIVE.");
        }
    }

    private static ApiException badPatch(String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-patch", "Invalid patch", detail);
    }

    private boolean isAdmin() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        return authentication != null && authorization.isUser(authentication)
                && authentication.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private static ResponseEntity<ProductView> withEtag(ResponseEntity.BodyBuilder builder, ProductView view) {
        return builder.eTag(view.etag()).body(view);
    }
}
