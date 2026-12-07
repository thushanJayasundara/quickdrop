package com.quickdrop.notification.domain;

import java.util.Set;

/** Who wants to watch an order: the token's subject and realm roles. */
public record Viewer(String subject, Set<String> roles) {
    public Viewer {
        roles = Set.copyOf(roles);
    }

    public boolean hasRole(String role) {
        return roles.contains(role);
    }
}
