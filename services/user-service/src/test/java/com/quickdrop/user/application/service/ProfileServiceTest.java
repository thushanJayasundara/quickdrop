package com.quickdrop.user.application.service;

import com.quickdrop.user.application.ForbiddenOperationException;
import com.quickdrop.user.application.ProfileNotFoundException;
import com.quickdrop.user.application.port.in.AuthenticatedUser;
import com.quickdrop.user.application.port.in.ManageProfileUseCase.AddAddressCommand;
import com.quickdrop.user.application.port.in.ManageProfileUseCase.UpdateContactCommand;
import com.quickdrop.user.application.port.out.ProfileRepository;
import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.AddressNotFoundException;
import com.quickdrop.user.domain.DomainRuleViolationException;
import com.quickdrop.user.domain.Role;
import com.quickdrop.user.domain.UserProfile;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Use case tests with an in-memory repository: no Spring, no database, no Docker. */
class ProfileServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-03T10:00:00Z"), ZoneOffset.UTC);

    private final InMemoryProfileRepository repository = new InMemoryProfileRepository();
    private final ProfileService service = new ProfileService(repository, CLOCK);

    private final AuthenticatedUser customer = new AuthenticatedUser("kc-customer", "aino@quickdrop.dev", "Aino", Role.CUSTOMER);
    private final AuthenticatedUser admin = new AuthenticatedUser("kc-admin", "anna@quickdrop.dev", "Anna", Role.ADMIN);

    @Test
    void firstCallRegistersTheProfile() {
        UserProfile profile = service.getOrRegister(customer);

        assertThat(profile.keycloakId()).isEqualTo("kc-customer");
        assertThat(profile.createdAt()).isEqualTo(CLOCK.instant());
        assertThat(repository.saves).isEqualTo(1);
    }

    @Test
    void laterCallsReturnTheSameProfileWithoutSaving() {
        UserProfile first = service.getOrRegister(customer);

        UserProfile second = service.getOrRegister(customer);

        assertThat(second.id()).isEqualTo(first.id());
        assertThat(repository.saves).isEqualTo(1);
    }

    @Test
    void roleChangeInKeycloakIsSyncedOnNextCall() {
        service.getOrRegister(customer);
        AuthenticatedUser promoted = new AuthenticatedUser("kc-customer", "aino@quickdrop.dev", "Aino", Role.PICKER);

        UserProfile profile = service.getOrRegister(promoted);

        assertThat(profile.role()).isEqualTo(Role.PICKER);
        assertThat(repository.saves).isEqualTo(2);
    }

    @Test
    void updatesContactDetails() {
        UserProfile profile = service.updateContact(customer, new UpdateContactCommand("Aino Virtanen", "+358401234567"));

        assertThat(profile.fullName()).isEqualTo("Aino Virtanen");
        assertThat(repository.findByKeycloakId("kc-customer")).get()
                .extracting(UserProfile::phone).isEqualTo("+358401234567");
    }

    @Test
    void addsAndRemovesAddresses() {
        Address home = service.addAddress(customer, command("Home", false));
        Address work = service.addAddress(customer, command("Work", false));

        service.removeAddress(customer, home.id());

        UserProfile profile = service.getOrRegister(customer);
        assertThat(profile.addresses()).extracting(Address::id).containsExactly(work.id());
        assertThat(profile.addresses().get(0).isDefault()).isTrue();
    }

    @Test
    void returnsOneOfMyAddresses() {
        Address home = service.addAddress(customer, command("Home", false));

        assertThat(service.getAddress(customer, home.id()).label()).isEqualTo("Home");
    }

    @Test
    void someoneElsesAddressLooksNotFound() {
        Address adminsHome = service.addAddress(admin, command("Admin home", false));

        // Not "forbidden": we don't even confirm that the id exists.
        assertThatThrownBy(() -> service.getAddress(customer, adminsHome.id()))
                .isInstanceOf(AddressNotFoundException.class);
    }

    @Test
    void usersCanReadTheirOwnProfileById() {
        UserProfile own = service.getOrRegister(customer);

        assertThat(service.getById(customer, own.id()).id()).isEqualTo(own.id());
    }

    @Test
    void usersCannotReadSomeoneElsesProfile() {
        UserProfile other = service.getOrRegister(admin);

        assertThatThrownBy(() -> service.getById(customer, other.id()))
                .isInstanceOf(ForbiddenOperationException.class);
    }

    @Test
    void unknownProfileIsNotFound() {
        assertThatThrownBy(() -> service.getById(admin, UUID.randomUUID()))
                .isInstanceOf(ProfileNotFoundException.class);
    }

    @Test
    void adminAssignsWorkplaceToStaff() {
        AuthenticatedUser picker = new AuthenticatedUser("kc-picker", "pia@quickdrop.dev", "Pia", Role.PICKER);
        UserProfile pickerProfile = service.getOrRegister(picker);
        UUID store = UUID.randomUUID();

        UserProfile updated = service.assignWorkplace(admin, pickerProfile.id(), store);

        assertThat(updated.workplaceId()).isEqualTo(store);
    }

    @Test
    void nonAdminCannotAssignWorkplace() {
        UserProfile own = service.getOrRegister(customer);

        assertThatThrownBy(() -> service.assignWorkplace(customer, own.id(), UUID.randomUUID()))
                .isInstanceOf(ForbiddenOperationException.class);
    }

    @Test
    void workplaceRuleFromTheDomainStillApplies() {
        UserProfile customerProfile = service.getOrRegister(customer);

        assertThatThrownBy(() -> service.assignWorkplace(admin, customerProfile.id(), UUID.randomUUID()))
                .isInstanceOf(DomainRuleViolationException.class);
    }

    private static AddAddressCommand command(String label, boolean makeDefault) {
        return new AddAddressCommand(label, "Mannerheimintie 1", "00100", "Helsinki", 60.17, 24.94, makeDefault);
    }

    /** A fake for the outbound port. Simpler and clearer than mocks for a repository. */
    static class InMemoryProfileRepository implements ProfileRepository {

        private final Map<UUID, UserProfile> byId = new HashMap<>();
        int saves;

        @Override
        public Optional<UserProfile> findByKeycloakId(String keycloakId) {
            return byId.values().stream().filter(p -> p.keycloakId().equals(keycloakId)).findFirst();
        }

        @Override
        public Optional<UserProfile> findById(UUID id) {
            return Optional.ofNullable(byId.get(id));
        }

        @Override
        public UserProfile save(UserProfile profile) {
            saves++;
            byId.put(profile.id(), profile);
            return profile;
        }
    }
}
