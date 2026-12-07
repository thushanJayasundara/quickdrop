package com.quickdrop.catalog.domain

/**
 * Business rule broken. The REST adapter maps it to 422/409; nothing here knows about HTTP.
 * A sealed class: the compiler knows every case, so a `when` over it must handle them all.
 */
sealed class CatalogException(message: String) : RuntimeException(message) {
    class InvalidPrice(message: String) : CatalogException(message)
    class InvalidProduct(message: String) : CatalogException(message)
    class InvalidCampaign(message: String) : CatalogException(message)
    class InvalidMarkdownRule(message: String) : CatalogException(message)
}
