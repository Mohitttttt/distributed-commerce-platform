package com.dcp.catalog.product;

import java.util.List;

/** A page of results with its metadata (§11). */
public record PageResponse<T>(List<T> content, PageMeta page) {

    public record PageMeta(int number, int size, long totalElements, int totalPages) {
    }
}
