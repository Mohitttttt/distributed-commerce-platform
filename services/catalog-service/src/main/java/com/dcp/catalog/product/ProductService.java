package com.dcp.catalog.product;

import com.dcp.catalog.cache.ProductCache;
import com.dcp.catalog.category.CategoryService;
import com.dcp.events.MessageContract;
import com.dcp.events.catalog.CatalogEvents;
import com.dcp.events.catalog.ProductEventPayload;
import com.dcp.messaging.outbox.OutboxWriter;
import com.dcp.web.error.ApiException;
import com.dcp.web.id.UuidV7;
import java.time.Clock;
import java.util.Currency;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Product use cases (PROJECT_SPEC.md §4.3). Writes run in one transaction that updates the
 * product, flushes it (taking the row lock and checking {@code @Version}) and only then appends
 * the event to the outbox, so events of one product are queued in commit order. The cache is
 * refreshed after commit, never inside the transaction (no network call in a transaction).
 * Reads are not transactional around the cache: the repository call is its own short transaction.
 */
@Service
public class ProductService {

    private final ProductRepository products;
    private final CategoryService categories;
    private final OutboxWriter outbox;
    private final ProductCache cache;
    private final Clock clock;

    public ProductService(ProductRepository products, CategoryService categories, OutboxWriter outbox,
                          ProductCache cache, Clock clock) {
        this.products = products;
        this.categories = categories;
        this.outbox = outbox;
        this.cache = cache;
        this.clock = clock;
    }

    /** Public read: only ACTIVE products exist for non-admins. Admins read the database directly. */
    public ProductView get(UUID id, boolean admin) {
        if (admin) {
            return products.findById(id).map(ProductView::from).orElseThrow(() -> notFound(id));
        }
        ProductView view = cache.get(id).orElseGet(() -> {
            ProductView fresh = products.findById(id).map(ProductView::from).orElseThrow(() -> notFound(id));
            cache.putIfAbsent(fresh);
            return fresh;
        });
        if (view.status() != ProductStatus.ACTIVE) {
            throw notFound(id);
        }
        return view;
    }

    public PageResponse<ProductView> list(ProductQuery query, boolean admin) {
        if (!admin) {
            if (query.status() != null && query.status() != ProductStatus.ACTIVE) {
                throw new ApiException(HttpStatus.FORBIDDEN, "forbidden", "Forbidden",
                        "Only administrators can list products that are not active.");
            }
            ProductQuery publicQuery = query.withStatus(ProductStatus.ACTIVE);
            ProductCache.PageLookup lookup = cache.lookupPage(publicQuery);
            if (lookup.page() != null) {
                return lookup.page();
            }
            PageResponse<ProductView> page = load(publicQuery);
            cache.storePage(lookup, page);
            return page;
        }
        return load(query);
    }

    /** Fresh database reads for the internal batch endpoint: prices must not come from a cache. */
    @Transactional(readOnly = true)
    public List<ProductView> findAll(List<UUID> ids) {
        return products.findAllById(ids).stream().map(ProductView::from).toList();
    }

    @Transactional
    public ProductView create(ProductRequests.CreateProductRequest request) {
        ProductStatus status = request.status() == null ? ProductStatus.DRAFT : request.status();
        if (status == ProductStatus.ARCHIVED) {
            throw invalid("status", "A product cannot be created archived.");
        }
        ProductDetails details = details(request.name(), request.description(), request.price(), request.currency(),
                request.categoryId());
        if (products.existsBySku(request.sku())) {
            throw skuTaken(request.sku());
        }
        Product product = new Product(UuidV7.generate(clock), request.sku(), details, status, clock.instant());
        try {
            products.saveAndFlush(product);
        } catch (DataIntegrityViolationException e) {
            throw skuTaken(request.sku());
        }
        return publish(product, CatalogEvents.PRODUCT_CREATED);
    }

    @Transactional
    public ProductView replace(UUID id, String ifMatch, ProductRequests.ReplaceProductRequest request) {
        if (ifMatch == null) {
            throw new ApiException(HttpStatus.PRECONDITION_REQUIRED, "precondition-required", "If-Match required",
                    "Send the product's current ETag in If-Match.");
        }
        Product product = products.findById(id).orElseThrow(() -> notFound(id));
        requireVersion(product, ifMatch);
        if (product.status() == ProductStatus.ARCHIVED) {
            throw new ApiException(HttpStatus.CONFLICT, "product-archived", "Product archived",
                    "An archived product cannot be changed.");
        }
        if (request.status() == ProductStatus.ARCHIVED) {
            throw invalid("status", "Archive a product with DELETE.");
        }
        product.apply(details(request.name(), request.description(), request.price(), request.currency(),
                request.categoryId()), request.status(), clock.instant());
        flushChecked(product);
        return publish(product, CatalogEvents.PRODUCT_UPDATED);
    }

    /** Idempotent: archiving an archived product changes nothing and emits nothing. */
    @Transactional
    public ProductView archive(UUID id, String ifMatch) {
        Product product = products.findById(id).orElseThrow(() -> notFound(id));
        if (ifMatch != null) {
            requireVersion(product, ifMatch);
        }
        if (product.status() == ProductStatus.ARCHIVED) {
            return ProductView.from(product);
        }
        product.archive(clock.instant());
        flushChecked(product);
        return publish(product, CatalogEvents.PRODUCT_ARCHIVED);
    }

    private ProductView publish(Product product, MessageContract<ProductEventPayload> contract) {
        ProductView view = ProductView.from(product);
        outbox.append(contract, CatalogEvents.AGGREGATE_TYPE, view.id().toString(), payload(view), view.id(), null);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                cache.refreshAfterWrite(view);
            }
        });
        return view;
    }

    private PageResponse<ProductView> load(ProductQuery query) {
        Page<Product> page = products.findAll(ProductSpecifications.matching(query), query.pageable());
        return new PageResponse<>(page.getContent().stream().map(ProductView::from).toList(),
                new PageResponse.PageMeta(page.getNumber(), page.getSize(), page.getTotalElements(),
                        page.getTotalPages()));
    }

    private ProductDetails details(String name, String description, java.math.BigDecimal price, String currency,
                                   UUID categoryId) {
        try {
            Currency.getInstance(currency);
        } catch (IllegalArgumentException e) {
            throw invalid("currency", "Unknown ISO 4217 currency '" + currency + "'.");
        }
        if (categoryId != null && !categories.exists(categoryId)) {
            throw invalid("categoryId", "Category " + categoryId + " does not exist.");
        }
        String cleanDescription = description == null || description.isBlank() ? null : description.strip();
        return new ProductDetails(name.strip(), cleanDescription, price.setScale(2), currency, categoryId);
    }

    /** A concurrent writer committed first ({@code @Version} check failed): the caller's ETag is stale. */
    private void flushChecked(Product product) {
        try {
            products.saveAndFlush(product);
        } catch (ObjectOptimisticLockingFailureException e) {
            throw stale();
        }
    }

    private static ApiException stale() {
        return new ApiException(HttpStatus.PRECONDITION_FAILED, "precondition-failed", "Precondition failed",
                "The product has changed; fetch it again and retry with its current ETag.");
    }

    private static void requireVersion(Product product, String ifMatch) {
        if (!ifMatch.strip().equals("\"" + product.version() + "\"")) {
            throw stale();
        }
    }

    static ProductEventPayload payload(ProductView view) {
        return new ProductEventPayload(view.id(), view.sku(), view.name(), view.price(), view.currency(),
                view.status().name(), view.categoryId(), view.version(), view.updatedAt());
    }

    private static ApiException notFound(UUID id) {
        return new ApiException(HttpStatus.NOT_FOUND, "not-found", "Not found", "Product " + id + " not found.");
    }

    private static ApiException skuTaken(String sku) {
        return new ApiException(HttpStatus.CONFLICT, "sku-exists", "SKU already exists",
                "A product with SKU " + sku + " already exists.");
    }

    private static ApiException invalid(String field, String detail) {
        return new ApiException(HttpStatus.BAD_REQUEST, "invalid-" + field.toLowerCase(java.util.Locale.ROOT),
                "Invalid " + field, detail);
    }
}
