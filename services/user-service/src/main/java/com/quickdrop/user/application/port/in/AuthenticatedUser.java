package com.quickdrop.user.application.port.in;

import com.quickdrop.user.domain.Role;

/** Who is calling, taken from the validated JWT by the web adapter. */
public record AuthenticatedUser(String keycloakId, String email, String fullName, Role role) {

    public boolean isAdmin() {
        return role == Role.ADMIN;
    }
}
