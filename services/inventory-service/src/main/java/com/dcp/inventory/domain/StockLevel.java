package com.dcp.inventory.domain;

/** One stock row as read under its lock. */
public record StockLevel(String sku, int onHand, int reserved) {

    public int available() {
        return onHand - reserved;
    }
}
