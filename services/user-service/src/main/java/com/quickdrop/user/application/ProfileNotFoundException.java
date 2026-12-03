package com.quickdrop.user.application;

import java.util.UUID;

public class ProfileNotFoundException extends RuntimeException {

    public ProfileNotFoundException(UUID profileId) {
        super("Profile " + profileId + " not found");
    }
}
