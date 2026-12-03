package com.quickdrop.user.adapter.out.persistence;

import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.Role;
import com.quickdrop.user.domain.UserProfile;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The persistence adapter against a real Postgres: Flyway schema, mapping both ways,
 * address sync, auditing and the aggregate version bump.
 *
 * <p>NOT_SUPPORTED: every adapter call commits its own transaction, like in production.
 * (The default @DataJpaTest rollback would hide the commit-time version increment.)
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Import({ProfilePersistenceAdapter.class, JpaAuditingConfig.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class ProfilePersistenceAdapterIT {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    ProfilePersistenceAdapter adapter;

    @Autowired
    UserProfileJpaRepository jpa;

    private static UserProfile newProfile() {
        return UserProfile.register("kc-" + UUID.randomUUID(), "aino@quickdrop.dev", "Aino", Role.CUSTOMER,
                Instant.now().truncatedTo(ChronoUnit.MICROS));
    }

    @Test
    void savesAndLoadsAProfileWithAddresses() {
        UserProfile profile = newProfile();
        profile.updateContact("Aino Virtanen", "+358401234567");
        Address home = profile.addAddress(Address.create("Home", "Mannerheimintie 1", "00100", "Helsinki", 60.17, 24.94), false);
        profile.addAddress(Address.create("Work", "Leiritie 1", "01600", "Vantaa", null, null), false);

        adapter.save(profile);
        UserProfile loaded = adapter.findByKeycloakId(profile.keycloakId()).orElseThrow();

        assertThat(loaded.id()).isEqualTo(profile.id());
        assertThat(loaded.fullName()).isEqualTo("Aino Virtanen");
        assertThat(loaded.createdAt()).isEqualTo(profile.createdAt());
        assertThat(loaded.addresses()).extracting(Address::label).containsExactly("Home", "Work");
        assertThat(loaded.address(home.id()).isDefault()).isTrue();
        assertThat(loaded.address(home.id()).lat()).isEqualTo(60.17);
    }

    @Test
    void removedAddressesAreDeletedFromTheDatabase() {
        UserProfile profile = newProfile();
        Address home = profile.addAddress(Address.create("Home", "Street 1", "00100", "Helsinki", null, null), false);
        profile.addAddress(Address.create("Work", "Street 2", "00100", "Helsinki", null, null), false);
        adapter.save(profile);

        UserProfile loaded = adapter.findById(profile.id()).orElseThrow();
        loaded.removeAddress(home.id());
        adapter.save(loaded);

        UserProfile reloaded = adapter.findById(profile.id()).orElseThrow();
        assertThat(reloaded.addresses()).extracting(Address::label).containsExactly("Work");
        assertThat(reloaded.addresses().get(0).isDefault()).isTrue();
    }

    @Test
    void auditColumnsAreFilledWithSystemWhenNoUserIsLoggedIn() {
        UserProfile profile = newProfile();
        profile.addAddress(Address.create("Home", "Street 1", "00100", "Helsinki", null, null), false);

        adapter.save(profile);

        UserProfileEntity entity = jpa.findWithAddressesById(profile.id()).orElseThrow();
        assertThat(entity.getCreatedBy()).isEqualTo(JpaAuditingConfig.SYSTEM_USER);
        assertThat(entity.getUpdatedBy()).isEqualTo(JpaAuditingConfig.SYSTEM_USER);
        assertThat(entity.getUpdatedAt()).isNotNull();
        assertThat(entity.getAddresses().get(0).getCreatedBy()).isEqualTo(JpaAuditingConfig.SYSTEM_USER);
    }

    @Test
    void changingOnlyAnAddressStillBumpsTheProfileVersion() {
        UserProfile profile = newProfile();
        adapter.save(profile);
        long versionBefore = jpa.findById(profile.id()).orElseThrow().getVersion();

        UserProfile loaded = adapter.findById(profile.id()).orElseThrow();
        loaded.addAddress(Address.create("Home", "Street 1", "00100", "Helsinki", null, null), false);
        adapter.save(loaded);

        long versionAfter = jpa.findById(profile.id()).orElseThrow().getVersion();
        assertThat(versionAfter).isGreaterThan(versionBefore);
    }
}
