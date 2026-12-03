package com.quickdrop.user.domain;

import java.util.Objects;
import java.util.UUID;
import java.util.regex.Pattern;

/** A delivery address. Only {@link UserProfile} changes the default flag, so it stays consistent. */
public final class Address {

    private static final Pattern POSTAL_CODE = Pattern.compile("^[0-9A-Za-z -]{3,10}$");

    private final UUID id;
    private final String label;
    private final String street;
    private final String postalCode;
    private final String city;
    private final Double lat;
    private final Double lng;
    private boolean defaultAddress;

    private Address(UUID id, String label, String street, String postalCode, String city,
                    Double lat, Double lng, boolean defaultAddress) {
        this.id = Objects.requireNonNull(id, "id");
        this.label = requireText(label, "label", 40);
        this.street = requireText(street, "street", 120);
        this.city = requireText(city, "city", 60);
        if (postalCode == null || !POSTAL_CODE.matcher(postalCode).matches()) {
            throw new DomainRuleViolationException("postal code is invalid");
        }
        this.postalCode = postalCode;
        if ((lat == null) != (lng == null)) {
            throw new DomainRuleViolationException("lat and lng must be given together");
        }
        if (lat != null && (lat < -90 || lat > 90 || lng < -180 || lng > 180)) {
            throw new DomainRuleViolationException("coordinates are out of range");
        }
        this.lat = lat;
        this.lng = lng;
        this.defaultAddress = defaultAddress;
    }

    /** Creates a new address with a fresh id. */
    public static Address create(String label, String street, String postalCode, String city,
                                 Double lat, Double lng) {
        return new Address(UUID.randomUUID(), label, street, postalCode, city, lat, lng, false);
    }

    /** Rebuilds an address loaded from storage. */
    public static Address restore(UUID id, String label, String street, String postalCode, String city,
                                  Double lat, Double lng, boolean defaultAddress) {
        return new Address(id, label, street, postalCode, city, lat, lng, defaultAddress);
    }

    void markDefault(boolean value) {
        this.defaultAddress = value;
    }

    private static String requireText(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new DomainRuleViolationException(field + " is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw new DomainRuleViolationException(field + " must be at most " + maxLength + " characters");
        }
        return trimmed;
    }

    public UUID id() { return id; }
    public String label() { return label; }
    public String street() { return street; }
    public String postalCode() { return postalCode; }
    public String city() { return city; }
    public Double lat() { return lat; }
    public Double lng() { return lng; }
    public boolean isDefault() { return defaultAddress; }
}
