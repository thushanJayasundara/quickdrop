package com.quickdrop.user.domain;

import java.util.Collection;

/** Platform roles. The source of truth is Keycloak; the profile keeps a copy for queries. */
public enum Role {
    ADMIN,
    VENUE,
    PICKER,
    COURIER,
    CUSTOMER;

    /** Staff roles belong to one workplace: a restaurant (VENUE) or a dark store (PICKER). */
    public boolean hasWorkplace() {
        return this == VENUE || this == PICKER;
    }

    /**
     * Picks the strongest role from the roles in a token. Declaration order is the precedence,
     * so a user with ADMIN and CUSTOMER is treated as ADMIN. No known role means CUSTOMER.
     */
    public static Role highestOf(Collection<String> roleNames) {
        for (Role role : values()) {
            if (roleNames.contains(role.name())) {
                return role;
            }
        }
        return CUSTOMER;
    }
}
