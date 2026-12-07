package com.quickdrop.venue.application

import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class VenueServiceTest {
    private val repo = InMemoryVenues()
    private val service = VenueService(repo, repo, repo)

    private val kuja = Venue(UUID.randomUUID(), "Kuja Burger", "burgers", "Tikkurilantie 1", GeoPoint(60.29, 25.04), open = true, prepMinutes = 15)
    private val lotus = Venue(UUID.randomUUID(), "Lotus Noodle House", "noodles", "Asematie 3", GeoPoint(60.29, 25.05), open = false, prepMinutes = 20)
    private val burger = MenuItem(UUID.randomUUID(), kuja.id, "Cheeseburger", "", "burgers", Cents(1290), available = true)
    private val fries = MenuItem(UUID.randomUUID(), kuja.id, "Fries", "", "sides", Cents(450), available = false)
    private val noodles = MenuItem(UUID.randomUUID(), lotus.id, "Pho", "", "soups", Cents(1450), available = true)

    private val veeti = Actor("veeti-sub", "veeti@quickdrop.dev", emailVerified = true, roles = setOf("VENUE"))
    private val admin = Actor("admin-sub", "admin@quickdrop.dev", emailVerified = true, roles = setOf("ADMIN"))
    private val customer = Actor("aino-sub", "aino@quickdrop.dev", emailVerified = true, roles = setOf("CUSTOMER"))

    init {
        listOf(kuja, lotus).forEach(repo::insert)
        listOf(burger, fries, noodles).forEach(repo::insert)
    }

    @Test
    fun `customers see open restaurants first, and a full menu`() {
        assertEquals(listOf("Kuja Burger", "Lotus Noodle House"), service.venues().map { it.name })
        assertEquals(listOf("Cheeseburger", "Fries"), service.venueWithMenu(kuja.id).items.map { it.name })
        assertFailsWith<VenueNotFoundException> { service.venueWithMenu(UUID.randomUUID()) }
    }

    @Test
    fun `an invite is claimed by the VENUE user with that verified email, once`() {
        repo.invite(kuja.id, StaffEmail.of("Veeti@QuickDrop.dev"))

        assertEquals(listOf(kuja.id), service.myVenues(veeti).map { it.id })
        assertTrue(repo.invites.isEmpty(), "the invite is used up")
        assertEquals(listOf(kuja.id), service.myVenues(veeti).map { it.id }, "and the link stays")
    }

    @Test
    fun `an invite is not claimed with an unverified email or without the VENUE role`() {
        repo.invite(kuja.id, StaffEmail.of("veeti@quickdrop.dev"))

        assertEquals(emptyList(), service.myVenues(veeti.copy(emailVerified = false)))
        assertEquals(emptyList(), service.myVenues(customer.copy(email = "veeti@quickdrop.dev")))
        assertEquals(1, repo.invites.size, "still waiting for the right person")
    }

    @Test
    fun `staff manage only their own restaurant, ADMIN manages any`() {
        repo.addStaff(kuja.id, veeti.userId)

        assertEquals(false, service.setOpen(veeti, kuja.id, open = false).open)
        assertFailsWith<NotStaffException> { service.setOpen(veeti, lotus.id, open = true) }
        assertFailsWith<NotStaffException> { service.updateMenuItem(customer, kuja.id, burger.id, Cents(1), null) }
        assertEquals(true, service.setOpen(admin, lotus.id, open = true).open)
    }

    @Test
    fun `the kitchen marks a dish sold out and changes a price`() {
        repo.addStaff(kuja.id, veeti.userId)

        val soldOut = service.updateMenuItem(veeti, kuja.id, burger.id, price = null, available = false)
        val repriced = service.updateMenuItem(veeti, kuja.id, burger.id, price = Cents(1390), available = null)

        assertEquals(false, soldOut.available)
        assertEquals(Cents(1390), repriced.price)
        assertEquals(false, repriced.available, "null leaves availability as it was")
        assertEquals(2, repriced.version)
        // a dish of another restaurant is not found through this one
        assertFailsWith<MenuItemNotFoundException> { service.updateMenuItem(veeti, kuja.id, noodles.id, Cents(1), null) }
    }

    @Test
    fun `two kitchen tablets change the same dish and the second one is told to reload`() {
        val first = repo.find(kuja.id, burger.id)!!
        val second = repo.find(kuja.id, burger.id)!!
        repo.update(first.copy(available = false))
        assertFailsWith<ConcurrentChangeException> { repo.update(second.copy(price = Cents(1))) }
    }

    @Test
    fun `only ADMIN adds restaurants, and they start closed`() {
        val new = NewVenue("Pizzeria Sole", "pizza", "Ratatie 5", GeoPoint(60.29, 25.05), 18)
        assertFailsWith<AdminOnlyException> { service.createVenue(veeti, new) }
        val created = service.createVenue(admin, new)
        assertEquals(false, created.open)
        assertEquals(created, service.venueWithMenu(created.id).venue)
    }

    @Test
    fun `staff add dishes and invite colleagues`() {
        repo.addStaff(kuja.id, veeti.userId)
        val dish = service.addMenuItem(veeti, kuja.id, NewMenuItem(" Veggie burger ", "oat patty", "burgers", Cents(1190)))
        service.invite(veeti, kuja.id, "new.cook@quickdrop.dev")

        assertEquals("Veggie burger", dish.name)
        assertTrue(dish.available)
        assertTrue(kuja.id to StaffEmail.of("new.cook@quickdrop.dev") in repo.invites)
    }

    @Test
    fun `a checkout quote has the restaurant and only its own dishes`() {
        val quote = service.quote(kuja.id, listOf(burger.id, fries.id, noodles.id, UUID.randomUUID()))

        assertEquals(kuja, quote.venue)
        assertEquals(setOf(burger.id, fries.id), quote.items.map { it.id }.toSet(), "noodles belong to another restaurant")
        assertFailsWith<IllegalArgumentException> { service.quote(kuja.id, List(101) { UUID.randomUUID() }) }
        assertFailsWith<VenueNotFoundException> { service.quote(UUID.randomUUID(), emptyList()) }
    }
}
