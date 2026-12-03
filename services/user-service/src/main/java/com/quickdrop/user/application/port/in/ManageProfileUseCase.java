package com.quickdrop.user.application.port.in;

import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.UserProfile;

import java.util.UUID;

/** Everything the outside world can do with profiles. Implemented by the application core. */
public interface ManageProfileUseCase {

    /** Returns the caller's profile, creating it on first login and syncing email/role from the token. */
    UserProfile getOrRegister(AuthenticatedUser caller);

    UserProfile updateContact(AuthenticatedUser caller, UpdateContactCommand command);

    Address addAddress(AuthenticatedUser caller, AddAddressCommand command);

    /** One of the caller's own addresses. */
    Address getAddress(AuthenticatedUser caller, UUID addressId);

    void removeAddress(AuthenticatedUser caller, UUID addressId);

    UserProfile setDefaultAddress(AuthenticatedUser caller, UUID addressId);

    /** Admins can read any profile; other users only their own. */
    UserProfile getById(AuthenticatedUser caller, UUID profileId);

    /** Admin only: link a VENUE or PICKER user to their restaurant or dark store. */
    UserProfile assignWorkplace(AuthenticatedUser caller, UUID profileId, UUID workplaceId);

    record UpdateContactCommand(String fullName, String phone) {
    }

    record AddAddressCommand(String label, String street, String postalCode, String city,
                             Double lat, Double lng, boolean makeDefault) {
    }
}
