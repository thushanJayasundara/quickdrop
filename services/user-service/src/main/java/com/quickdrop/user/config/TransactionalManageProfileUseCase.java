package com.quickdrop.user.config;

import com.quickdrop.user.application.port.in.AuthenticatedUser;
import com.quickdrop.user.application.port.in.ManageProfileUseCase;
import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.UserProfile;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.function.Supplier;

/**
 * Runs every use case in one database transaction, so "load, change, save" is atomic and the
 * entity @Version check catches concurrent updates. Keeps transaction code out of the application core.
 *
 * <p>First-login race: two parallel requests from a new user may both try to insert the profile.
 * The unique key on keycloak_id rejects the second one; we retry once and then find the existing row.
 */
class TransactionalManageProfileUseCase implements ManageProfileUseCase {

    private final ManageProfileUseCase delegate;
    private final TransactionTemplate tx;

    TransactionalManageProfileUseCase(ManageProfileUseCase delegate, TransactionTemplate tx) {
        this.delegate = delegate;
        this.tx = tx;
    }

    @Override
    public UserProfile getOrRegister(AuthenticatedUser caller) {
        return inTx(() -> delegate.getOrRegister(caller));
    }

    @Override
    public UserProfile updateContact(AuthenticatedUser caller, UpdateContactCommand command) {
        return inTx(() -> delegate.updateContact(caller, command));
    }

    @Override
    public Address addAddress(AuthenticatedUser caller, AddAddressCommand command) {
        return inTx(() -> delegate.addAddress(caller, command));
    }

    @Override
    public Address getAddress(AuthenticatedUser caller, UUID addressId) {
        return inTx(() -> delegate.getAddress(caller, addressId));
    }

    @Override
    public void removeAddress(AuthenticatedUser caller, UUID addressId) {
        inTx(() -> {
            delegate.removeAddress(caller, addressId);
            return null;
        });
    }

    @Override
    public UserProfile setDefaultAddress(AuthenticatedUser caller, UUID addressId) {
        return inTx(() -> delegate.setDefaultAddress(caller, addressId));
    }

    @Override
    public UserProfile getById(AuthenticatedUser caller, UUID profileId) {
        return inTx(() -> delegate.getById(caller, profileId));
    }

    @Override
    public UserProfile assignWorkplace(AuthenticatedUser caller, UUID profileId, UUID workplaceId) {
        return inTx(() -> delegate.assignWorkplace(caller, profileId, workplaceId));
    }

    private <T> T inTx(Supplier<T> work) {
        try {
            return tx.execute(status -> work.get());
        } catch (DataIntegrityViolationException firstLoginRace) {
            return tx.execute(status -> work.get());
        }
    }
}
