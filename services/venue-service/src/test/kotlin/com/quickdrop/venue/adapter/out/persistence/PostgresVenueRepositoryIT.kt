package com.quickdrop.venue.adapter.out.persistence

import com.quickdrop.venue.application.Actor
import com.quickdrop.venue.application.ConcurrentChangeException
import com.quickdrop.venue.application.VenueService
import com.quickdrop.venue.domain.Cents
import com.quickdrop.venue.domain.GeoPoint
import com.quickdrop.venue.domain.MenuItem
import com.quickdrop.venue.domain.StaffEmail
import com.quickdrop.venue.domain.Venue
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Against a real Postgres 16 in Docker (Testcontainers), with the real Flyway migrations. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PostgresVenueRepositoryIT {
    private val postgres = PostgreSQLContainer<Nothing>("postgres:16-alpine")
    private lateinit var db: Database
    private lateinit var repo: PostgresVenueRepository

    @BeforeAll
    fun start() {
        postgres.start()
        db = Database.connect(postgres.jdbcUrl, postgres.username, postgres.password)
        db.migrate()
        repo = PostgresVenueRepository(db)
    }

    @AfterAll
    fun stop() {
        db.close()
        postgres.stop()
    }

    private fun venue(): Venue =
        Venue(UUID.randomUUID(), "Test Kitchen", "test", "Testikatu 1", GeoPoint(60.29, 25.04), open = true, prepMinutes = 10).also(repo::insert)

    @Test
    fun `the demo restaurants and menus are seeded`() {
        val kuja = repo.find(UUID.fromString("bee00000-0000-4000-8000-000000000001"))!!
        assertEquals("Kuja Burger", kuja.name)
        assertEquals(7, repo.menu(kuja.id).size) // 4 from V2 + 3 from the generated V3 seed
        assertEquals(false, repo.find(UUID.fromString("bee00000-0000-4000-8000-000000000004"))!!.open)
        assertEquals(8, repo.all().count { it.id.toString().startsWith("bee00000-") }) // seeded: 4 Tikkurila, 2 Kallio, 2 Tapiola (other tests add their own)
    }

    @Test
    fun `the demo kitchen user claims five restaurants on first login`() {
        val veeti = Actor("veeti-${UUID.randomUUID()}", "Venue@QuickDrop.dev", emailVerified = true, roles = setOf("VENUE"))
        val mine = VenueService(repo, repo, repo).myVenues(veeti).map { it.name }.toSet()
        assertEquals(setOf("Kuja Burger", "Lotus Noodle House", "Pizzeria Sole", "Kallio Grill House", "Tapiola Thai"), mine)
        assertEquals(0, repo.redeemInvites(StaffEmail.of("venue@quickdrop.dev"), "someone-else"), "invites are used up")
    }

    @Test
    fun `updates are version-checked`() {
        val v = venue()
        val saved = repo.update(v.copy(open = false))
        assertEquals(1, saved.version)
        assertFailsWith<ConcurrentChangeException> { repo.update(v.copy(prepMinutes = 30)) } // still version 0
        assertEquals(false, repo.find(v.id)!!.open)

        val dish = MenuItem(UUID.randomUUID(), v.id, "Soup", "", "soups", Cents(900), available = true).also(repo::insert)
        repo.update(dish.copy(available = false))
        assertFailsWith<ConcurrentChangeException> { repo.update(dish.copy(price = Cents(1000))) }
    }

    @Test
    fun `a quote never returns another restaurant's dish`() {
        val a = venue(); val b = venue()
        val soup = MenuItem(UUID.randomUUID(), a.id, "Soup", "", "soups", Cents(900), available = true).also(repo::insert)
        val cake = MenuItem(UUID.randomUUID(), b.id, "Cake", "", "dessert", Cents(500), available = true).also(repo::insert)

        assertEquals(listOf(soup.id), repo.items(a.id, listOf(soup.id, cake.id)).map { it.id })
        assertNull(repo.find(a.id, cake.id))
    }

    @Test
    fun `invites are case-insensitive and a second invite to the same email is harmless`() {
        val v = venue()
        repo.invite(v.id, StaffEmail.of("cook@example.com"))
        repo.invite(v.id, StaffEmail.of("COOK@example.com"))
        assertEquals(1, repo.redeemInvites(StaffEmail.of("Cook@Example.com"), "cook-sub"))
        assertTrue(v.id in repo.venuesOf("cook-sub"))
    }
}
