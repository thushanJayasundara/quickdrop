package com.quickdrop.user.domain;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * A user's profile. Identity (login, password, roles) lives in Keycloak; this aggregate holds
 * everything else and is linked to Keycloak by {@code keycloakId} (the JWT "sub" claim).
 *
 * <p>Rules enforced here:
 * <ul>
 *   <li>at most {@value #MAX_ADDRESSES} addresses, and exactly one default when any exist</li>
 *   <li>only staff roles (VENUE, PICKER) can be linked to a workplace</li>
 *   <li>name and phone are validated</li>
 * </ul>
 */
public final class UserProfile {

    public static final int MAX_ADDRESSES = 5;
    private static final Pattern PHONE = Pattern.compile("^\\+?[0-9 ]{7,20}$");

    private final UUID id;
    private final String keycloakId;
    private final Instant createdAt;
    private final List<Address> addresses;
    private String email;
    private String fullName;
    private String phone;
    private Role role;
    private UUID workplaceId;

    private UserProfile(UUID id, String keycloakId, String email, String fullName, String phone,
                        Role role, UUID workplaceId, Instant createdAt, List<Address> addresses) {
        this.id = Objects.requireNonNull(id, "id");
        if (keycloakId == null || keycloakId.isBlank()) {
            throw new DomainRuleViolationException("keycloakId is required");
        }
        this.keycloakId = keycloakId;
        this.email = requireEmail(email);
        this.fullName = requireName(fullName);
        this.phone = validPhone(phone);
        this.role = Objects.requireNonNull(role, "role");
        this.workplaceId = workplaceId;
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt");
        this.addresses = new ArrayList<>(addresses);
    }

    /** First login: create a profile from the identity in the token. */
    public static UserProfile register(String keycloakId, String email, String fullName, Role role, Instant now) {
        return new UserProfile(UUID.randomUUID(), keycloakId, email, fullName, null, role, null, now, List.of());
    }

    /** Rebuilds a profile loaded from storage. */
    public static UserProfile restore(UUID id, String keycloakId, String email, String fullName, String phone,
                                      Role role, UUID workplaceId, Instant createdAt, List<Address> addresses) {
        return new UserProfile(id, keycloakId, email, fullName, phone, role, workplaceId, createdAt, addresses);
    }

    /**
     * Keycloak is the source of truth for email and role. Returns true if anything changed.
     * Losing a staff role also removes the workplace link.
     */
    public boolean syncIdentity(String newEmail, Role newRole) {
        String checkedEmail = requireEmail(newEmail);
        boolean changed = !checkedEmail.equals(email) || newRole != role;
        this.email = checkedEmail;
        this.role = Objects.requireNonNull(newRole, "role");
        if (!role.hasWorkplace()) {
            changed |= workplaceId != null;
            this.workplaceId = null;
        }
        return changed;
    }

    public void updateContact(String newFullName, String newPhone) {
        this.fullName = requireName(newFullName);
        this.phone = validPhone(newPhone);
    }

    public void assignWorkplace(UUID newWorkplaceId) {
        Objects.requireNonNull(newWorkplaceId, "workplaceId");
        if (!role.hasWorkplace()) {
            throw new DomainRuleViolationException("only VENUE or PICKER users can have a workplace, this user is " + role);
        }
        this.workplaceId = newWorkplaceId;
    }

    /** Adds an address. The first address is always the default. */
    public Address addAddress(Address address, boolean makeDefault) {
        Objects.requireNonNull(address, "address");
        if (addresses.size() >= MAX_ADDRESSES) {
            throw new DomainRuleViolationException("a profile can have at most " + MAX_ADDRESSES + " addresses");
        }
        addresses.add(address);
        if (makeDefault || addresses.size() == 1) {
            setDefaultAddress(address.id());
        } else {
            address.markDefault(false);
        }
        return address;
    }

    /** Removes an address. If it was the default, the oldest remaining address becomes the default. */
    public void removeAddress(UUID addressId) {
        Address removed = address(addressId);
        addresses.remove(removed);
        if (removed.isDefault() && !addresses.isEmpty()) {
            addresses.get(0).markDefault(true);
        }
    }

    public void setDefaultAddress(UUID addressId) {
        Address target = address(addressId);
        for (Address address : addresses) {
            address.markDefault(address == target);
        }
    }

    /** One of this profile's addresses. Unknown ids, or ids of another user's address, are not found. */
    public Address address(UUID addressId) {
        return addresses.stream()
                .filter(a -> a.id().equals(addressId))
                .findFirst()
                .orElseThrow(() -> new AddressNotFoundException(addressId));
    }

    private static String requireEmail(String value) {
        if (value == null || value.isBlank() || !value.contains("@") || value.length() > 254) {
            throw new DomainRuleViolationException("a valid email is required");
        }
        return value.trim().toLowerCase();
    }

    private static String requireName(String value) {
        if (value == null || value.isBlank()) {
            throw new DomainRuleViolationException("full name is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() > 100) {
            throw new DomainRuleViolationException("full name must be at most 100 characters");
        }
        return trimmed;
    }

    private static String validPhone(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (!PHONE.matcher(trimmed).matches()) {
            throw new DomainRuleViolationException("phone number is invalid");
        }
        return trimmed;
    }

    public UUID id() { return id; }
    public String keycloakId() { return keycloakId; }
    public String email() { return email; }
    public String fullName() { return fullName; }
    public String phone() { return phone; }
    public Role role() { return role; }
    public UUID workplaceId() { return workplaceId; }
    public Instant createdAt() { return createdAt; }
    public List<Address> addresses() { return Collections.unmodifiableList(addresses); }
}
