package com.quickdrop.venue.adapter.`in`.web

import com.quickdrop.venue.application.VenueMenu
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.Venue
import kotlinx.serialization.Serializable

/* JSON shapes of the REST API, kept apart from the domain (no serialization annotations there). */

@Serializable
data class VenueDto(
    val id: String, val name: String, val cuisine: String, val address: String,
    val lat: Double, val lng: Double, val open: Boolean, val prepMinutes: Int, val version: Int,
) {
    companion object {
        fun of(v: Venue) = VenueDto(v.id.toString(), v.name, v.cuisine, v.address, v.location.lat, v.location.lng, v.open, v.prepMinutes, v.version)
    }
}

@Serializable
data class MenuItemDto(
    val id: String, val name: String, val description: String, val category: String,
    val priceCents: Long, val available: Boolean, val version: Int,
) {
    companion object {
        fun of(i: MenuItem) = MenuItemDto(i.id.toString(), i.name, i.description, i.category, i.price.value, i.available, i.version)
    }
}

@Serializable
data class VenueMenuDto(val venue: VenueDto, val items: List<MenuItemDto>) {
    companion object {
        fun of(m: VenueMenu) = VenueMenuDto(VenueDto.of(m.venue), m.items.map(MenuItemDto::of))
    }
}

@Serializable data class CreateVenueRequest(val name: String, val cuisine: String, val address: String, val lat: Double, val lng: Double, val prepMinutes: Int)
@Serializable data class SetOpenRequest(val open: Boolean)
@Serializable data class InviteRequest(val email: String)
@Serializable data class AddMenuItemRequest(val name: String, val description: String = "", val category: String, val priceCents: Long)
@Serializable data class UpdateMenuItemRequest(val priceCents: Long? = null, val available: Boolean? = null)
@Serializable data class Problem(val title: String, val status: Int, val detail: String)
