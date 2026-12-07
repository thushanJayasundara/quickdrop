package com.quickdrop.catalog.domain

import java.util.UUID

/**
 * Something a dark store sells. The catalog owns names and categories; other services keep
 * only the product id (and copy the name into an order line as a snapshot).
 *
 * @param category      groups products for markdown rules ("dairy", "bakery", ...)
 * @param shelfLifeDays null for products that do not go off (batteries, soap)
 */
data class Product(
    val id: UUID,
    val sku: String,
    val name: String,
    val category: String,
    val shelfLifeDays: Int?,
) {
    init {
        if (sku.isBlank()) throw CatalogException.InvalidProduct("sku is required")
        if (name.isBlank()) throw CatalogException.InvalidProduct("name is required")
        if (category.isBlank()) throw CatalogException.InvalidProduct("category is required")
        if (shelfLifeDays != null && shelfLifeDays < 1) {
            throw CatalogException.InvalidProduct("shelf life must be at least 1 day")
        }
    }

    val isPerishable: Boolean get() = shelfLifeDays != null
}
