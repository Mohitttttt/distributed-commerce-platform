package com.dcp.order.api;

import com.dcp.order.order.CatalogClient.CatalogUnavailableException;
import com.dcp.order.order.OrderService;
import com.dcp.order.order.OrderService.CancelResult;
import com.dcp.order.order.OrderService.CreateOrderRequest;
import com.dcp.order.order.OrderService.OrderPage;
import com.dcp.order.order.OrderService.OrderView;
import com.dcp.order.order.OrderService.StoredResponse;
import com.dcp.web.error.Problems;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.UUID;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Customer order endpoints (PROJECT_SPEC.md §4.5). */
@RestController
@RequestMapping("/api/v1/orders")
public class OrderController {

    private final OrderService orders;

    public OrderController(OrderService orders) {
        this.orders = orders;
    }

    /** 202 with Location; a repeated Idempotency-Key replays the stored response (R3). */
    @PostMapping
    public ResponseEntity<String> create(@RequestHeader(value = "Idempotency-Key", required = false) String key,
                                         @RequestBody CreateOrderRequest request, Authentication authentication) {
        StoredResponse response = orders.create(caller(authentication), key, request);
        return ResponseEntity.status(response.status()).contentType(MediaType.APPLICATION_JSON)
                .location(URI.create("/api/v1/orders/" + response.orderId()))
                .header("Idempotent-Replayed", String.valueOf(response.replayed())).body(response.body());
    }

    @GetMapping("/{id}")
    public OrderView get(@PathVariable UUID id, Authentication authentication) {
        return orders.get(id, caller(authentication), isAdmin(authentication));
    }

    @GetMapping
    public OrderPage list(@RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size,
                          Authentication authentication) {
        return orders.list(caller(authentication), page, size);
    }

    /** 202 when handed off to cancellation or already cancelling; 409 otherwise (F3, F31). */
    @PostMapping("/{id}/cancel")
    public ResponseEntity<OrderView> cancel(@PathVariable UUID id, Authentication authentication) {
        CancelResult result = orders.cancel(id, caller(authentication), isAdmin(authentication));
        return ResponseEntity.status(result.accepted() ? HttpStatus.ACCEPTED : HttpStatus.CONFLICT)
                .body(result.order());
    }

    /** F18: no order was persisted and the key was not completed, so the client may retry. */
    @ExceptionHandler(CatalogUnavailableException.class)
    ResponseEntity<ProblemDetail> catalogUnavailable(CatalogUnavailableException e, HttpServletRequest request) {
        ProblemDetail problem = Problems.problem(HttpStatus.SERVICE_UNAVAILABLE, "catalog-unavailable",
                "Catalog unavailable", "The product catalog is unavailable; no order was created. Retry later with "
                        + "the same Idempotency-Key.", request);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header(HttpHeaders.RETRY_AFTER, "5")
                .contentType(MediaType.APPLICATION_PROBLEM_JSON).body(problem);
    }

    private static UUID caller(Authentication authentication) {
        return UUID.fromString(authentication.getName());
    }

    private static boolean isAdmin(Authentication authentication) {
        return authentication.getAuthorities().stream().anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}
