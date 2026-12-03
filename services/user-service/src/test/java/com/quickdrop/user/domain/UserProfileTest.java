package com.quickdrop.user.domain;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UserProfileTest {

    private static final Instant NOW = Instant.parse("2026-12-03T10:00:00Z");

    private static UserProfile customer() {
        return UserProfile.register("kc-1", "Aino@Example.com", "Aino Customer", Role.CUSTOMER, NOW);
    }

    private static Address home() {
        return Address.create("Home", "Mannerheimintie 1", "00100", "Helsinki", 60.17, 24.94);
    }

    private static Address work() {
        return Address.create("Work", "Leiritie 1", "01600", "Vantaa", null, null);
    }

    @Nested
    class Registration {

        @Test
        void normalisesEmailAndStartsWithoutAddresses() {
            UserProfile profile = customer();

            assertThat(profile.email()).isEqualTo("aino@example.com");
            assertThat(profile.role()).isEqualTo(Role.CUSTOMER);
            assertThat(profile.addresses()).isEmpty();
            assertThat(profile.createdAt()).isEqualTo(NOW);
        }

        @Test
        void rejectsMissingEmail() {
            assertThatThrownBy(() -> UserProfile.register("kc-1", "not-an-email", "Aino", Role.CUSTOMER, NOW))
                    .isInstanceOf(DomainRuleViolationException.class);
        }

        @Test
        void rejectsBlankName() {
            assertThatThrownBy(() -> UserProfile.register("kc-1", "a@b.fi", "  ", Role.CUSTOMER, NOW))
                    .isInstanceOf(DomainRuleViolationException.class);
        }
    }

    @Nested
    class Contact {

        @Test
        void updatesNameAndPhone() {
            UserProfile profile = customer();

            profile.updateContact("  Aino Virtanen ", "+358 40 123 4567");

            assertThat(profile.fullName()).isEqualTo("Aino Virtanen");
            assertThat(profile.phone()).isEqualTo("+358 40 123 4567");
        }

        @Test
        void blankPhoneClearsIt() {
            UserProfile profile = customer();
            profile.updateContact("Aino", "+358401234567");

            profile.updateContact("Aino", " ");

            assertThat(profile.phone()).isNull();
        }

        @Test
        void rejectsInvalidPhone() {
            assertThatThrownBy(() -> customer().updateContact("Aino", "call me"))
                    .isInstanceOf(DomainRuleViolationException.class)
                    .hasMessageContaining("phone");
        }
    }

    @Nested
    class Addresses {

        @Test
        void firstAddressBecomesDefault() {
            UserProfile profile = customer();

            Address added = profile.addAddress(home(), false);

            assertThat(added.isDefault()).isTrue();
        }

        @Test
        void laterAddressIsNotDefaultUnlessAsked() {
            UserProfile profile = customer();
            profile.addAddress(home(), false);

            Address second = profile.addAddress(work(), false);

            assertThat(second.isDefault()).isFalse();
            assertThat(profile.addresses()).filteredOn(Address::isDefault).hasSize(1);
        }

        @Test
        void makeDefaultMovesTheDefault() {
            UserProfile profile = customer();
            Address first = profile.addAddress(home(), false);

            Address second = profile.addAddress(work(), true);

            assertThat(second.isDefault()).isTrue();
            assertThat(first.isDefault()).isFalse();
        }

        @Test
        void allowsAtMostFiveAddresses() {
            UserProfile profile = customer();
            for (int i = 0; i < UserProfile.MAX_ADDRESSES; i++) {
                profile.addAddress(home(), false);
            }

            assertThatThrownBy(() -> profile.addAddress(home(), false))
                    .isInstanceOf(DomainRuleViolationException.class)
                    .hasMessageContaining("at most 5");
        }

        @Test
        void removingTheDefaultPromotesTheOldestRemaining() {
            UserProfile profile = customer();
            Address first = profile.addAddress(home(), false);
            Address second = profile.addAddress(work(), false);
            Address third = profile.addAddress(home(), false);

            profile.removeAddress(first.id());

            assertThat(profile.addresses()).containsExactly(second, third);
            assertThat(second.isDefault()).isTrue();
            assertThat(third.isDefault()).isFalse();
        }

        @Test
        void setDefaultKeepsExactlyOneDefault() {
            UserProfile profile = customer();
            profile.addAddress(home(), false);
            Address second = profile.addAddress(work(), false);

            profile.setDefaultAddress(second.id());

            assertThat(profile.addresses()).filteredOn(Address::isDefault).containsExactly(second);
        }

        @Test
        void findsOneOfItsOwnAddresses() {
            UserProfile profile = customer();
            Address home = profile.addAddress(home(), false);

            assertThat(profile.address(home.id())).isSameAs(home);
        }

        @Test
        void unknownAddressIsNotFound() {
            UserProfile profile = customer();

            assertThatThrownBy(() -> profile.removeAddress(UUID.randomUUID()))
                    .isInstanceOf(AddressNotFoundException.class);
        }

        @Test
        void rejectsHalfCoordinates() {
            assertThatThrownBy(() -> Address.create("Home", "Street 1", "00100", "Helsinki", 60.1, null))
                    .isInstanceOf(DomainRuleViolationException.class);
        }

        @Test
        void addressListCannotBeChangedFromOutside() {
            UserProfile profile = customer();

            assertThatThrownBy(() -> profile.addresses().add(home()))
                    .isInstanceOf(UnsupportedOperationException.class);
        }
    }

    @Nested
    class Workplace {

        @Test
        void venueStaffCanBeLinkedToTheirRestaurant() {
            UserProfile venue = UserProfile.register("kc-2", "v@q.dev", "Veeti", Role.VENUE, NOW);
            UUID restaurant = UUID.randomUUID();

            venue.assignWorkplace(restaurant);

            assertThat(venue.workplaceId()).isEqualTo(restaurant);
        }

        @Test
        void customersCannotHaveAWorkplace() {
            assertThatThrownBy(() -> customer().assignWorkplace(UUID.randomUUID()))
                    .isInstanceOf(DomainRuleViolationException.class);
        }

        @Test
        void losingTheStaffRoleRemovesTheWorkplace() {
            UserProfile picker = UserProfile.register("kc-3", "p@q.dev", "Pia", Role.PICKER, NOW);
            picker.assignWorkplace(UUID.randomUUID());

            boolean changed = picker.syncIdentity("p@q.dev", Role.CUSTOMER);

            assertThat(changed).isTrue();
            assertThat(picker.workplaceId()).isNull();
        }

        @Test
        void syncWithSameIdentityReportsNoChange() {
            UserProfile profile = customer();

            assertThat(profile.syncIdentity("AINO@example.com", Role.CUSTOMER)).isFalse();
        }
    }

    @Nested
    class Roles {

        @Test
        void highestRoleWins() {
            assertThat(Role.highestOf(java.util.List.of("CUSTOMER", "ADMIN"))).isEqualTo(Role.ADMIN);
            assertThat(Role.highestOf(java.util.List.of("offline_access"))).isEqualTo(Role.CUSTOMER);
        }
    }
}
