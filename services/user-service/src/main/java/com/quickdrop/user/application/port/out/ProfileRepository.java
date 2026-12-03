package com.quickdrop.user.application.port.out;

import com.quickdrop.user.domain.UserProfile;

import java.util.Optional;
import java.util.UUID;

/** Storage for profiles. Implemented by the persistence adapter. */
public interface ProfileRepository {

    Optional<UserProfile> findByKeycloakId(String keycloakId);

    Optional<UserProfile> findById(UUID id);

    /** Inserts or updates the profile, including its addresses, and returns the stored version. */
    UserProfile save(UserProfile profile);
}
