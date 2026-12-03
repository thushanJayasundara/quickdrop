package com.quickdrop.user.adapter.out.persistence;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.springframework.data.annotation.CreatedDate;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "addresses")
class AddressEntity extends AuditedEntity {

    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "profile_id", nullable = false)
    private UserProfileEntity profile;

    @Column(nullable = false)
    private String label;

    @Column(nullable = false)
    private String street;

    @Column(name = "postal_code", nullable = false)
    private String postalCode;

    @Column(nullable = false)
    private String city;

    private Double lat;

    private Double lng;

    @Column(name = "is_default", nullable = false)
    private boolean defaultAddress;

    /** Keeps the order the user added addresses in. */
    @Column(nullable = false)
    private int position;

    /** Addresses have no business "created" time, so Spring auditing sets it. */
    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    protected AddressEntity() {
    }

    AddressEntity(UUID id, UserProfileEntity profile) {
        this.id = id;
        this.profile = profile;
    }

    UUID getId() { return id; }
    String getLabel() { return label; }
    void setLabel(String label) { this.label = label; }
    String getStreet() { return street; }
    void setStreet(String street) { this.street = street; }
    String getPostalCode() { return postalCode; }
    void setPostalCode(String postalCode) { this.postalCode = postalCode; }
    String getCity() { return city; }
    void setCity(String city) { this.city = city; }
    Double getLat() { return lat; }
    void setLat(Double lat) { this.lat = lat; }
    Double getLng() { return lng; }
    void setLng(Double lng) { this.lng = lng; }
    boolean isDefaultAddress() { return defaultAddress; }
    void setDefaultAddress(boolean defaultAddress) { this.defaultAddress = defaultAddress; }
    int getPosition() { return position; }
    void setPosition(int position) { this.position = position; }
}
