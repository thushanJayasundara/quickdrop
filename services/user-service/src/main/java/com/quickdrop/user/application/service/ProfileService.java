package com.quickdrop.user.application.service;

import com.quickdrop.user.application.ForbiddenOperationException;
import com.quickdrop.user.application.ProfileNotFoundException;
import com.quickdrop.user.application.port.in.AuthenticatedUser;
import com.quickdrop.user.application.port.in.ManageProfileUseCase;
import com.quickdrop.user.application.port.out.ProfileRepository;
import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.UserProfile;

import java.time.Clock;
import java.util.Objects;
import java.util.UUID;

/**
 * Use case implementation. Plain Java on purpose: no Spring or JPA here, so it is unit tested
 * with an in-memory repository. Transactions are added around it in the config package.
 */
public class ProfileService implements ManageProfileUseCase {

    private final ProfileRepository repository;
    private final Clock clock;

    public ProfileService(ProfileRepository repository, Clock clock) {
        this.repository = Objects.requireNonNull(repository);
        this.clock = Objects.requireNonNull(clock);
    }

    @Override
    public UserProfile getOrRegister(AuthenticatedUser caller) {
        return repository.findByKeycloakId(caller.keycloakId())
                .map(existing -> existing.syncIdentity(caller.email(), caller.role())
                        ? repository.save(existing)
                        : existing)
                .orElseGet(() -> repository.save(UserProfile.register(
                        caller.keycloakId(), caller.email(), caller.fullName(), caller.role(), clock.instant())));
    }

    @Override
    public UserProfile updateContact(AuthenticatedUser caller, UpdateContactCommand command) {
        UserProfile profile = getOrRegister(caller);
        profile.updateContact(command.fullName(), command.phone());
        return repository.save(profile);
    }

    @Override
    public Address addAddress(AuthenticatedUser caller, AddAddressCommand command) {
        UserProfile profile = getOrRegister(caller);
        Address address = profile.addAddress(
                Address.create(command.label(), command.street(), command.postalCode(), command.city(),
                        command.lat(), command.lng()),
                command.makeDefault());
        UserProfile saved = repository.save(profile);
        return saved.addresses().stream()
                .filter(a -> a.id().equals(address.id()))
                .findFirst()
                .orElseThrow();
    }

    @Override
    public Address getAddress(AuthenticatedUser caller, UUID addressId) {
        // Looked up inside the caller's own profile, so nobody can read another user's address by guessing an id.
        return getOrRegister(caller).address(addressId);
    }

    @Override
    public void removeAddress(AuthenticatedUser caller, UUID addressId) {
        UserProfile profile = getOrRegister(caller);
        profile.removeAddress(addressId);
        repository.save(profile);
    }

    @Override
    public UserProfile setDefaultAddress(AuthenticatedUser caller, UUID addressId) {
        UserProfile profile = getOrRegister(caller);
        profile.setDefaultAddress(addressId);
        return repository.save(profile);
    }

    @Override
    public UserProfile getById(AuthenticatedUser caller, UUID profileId) {
        UserProfile profile = repository.findById(profileId)
                .orElseThrow(() -> new ProfileNotFoundException(profileId));
        if (!caller.isAdmin() && !profile.keycloakId().equals(caller.keycloakId())) {
            // Same answer as "not found" would leak less, but a clear 403 is easier to debug in a prototype.
            throw new ForbiddenOperationException("you can only read your own profile");
        }
        return profile;
    }

    @Override
    public UserProfile assignWorkplace(AuthenticatedUser caller, UUID profileId, UUID workplaceId) {
        if (!caller.isAdmin()) {
            throw new ForbiddenOperationException("only admins can assign a workplace");
        }
        UserProfile profile = repository.findById(profileId)
                .orElseThrow(() -> new ProfileNotFoundException(profileId));
        profile.assignWorkplace(workplaceId);
        return repository.save(profile);
    }
}
