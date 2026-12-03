package com.quickdrop.user.adapter.out.persistence;

import com.quickdrop.user.domain.Role;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * created_at comes from the domain ("when did this user join" is a business fact, set with a testable Clock).
 * created_by / updated_at / updated_by come from Spring auditing via {@link AuditedEntity}.
 */
@Entity
@Table(name = "user_profiles")
class UserProfileEntity extends AuditedEntity {

    @Id
    private UUID id;

    @Column(name = "keycloak_id", nullable = false, unique = true, updatable = false)
    private String keycloakId;

    @Column(nullable = false)
    private String email;

    @Column(name = "full_name", nullable = false)
    private String fullName;

    private String phone;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Role role;

    @Column(name = "workplace_id")
    private UUID workplaceId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    /** Optimistic locking. Null means "not saved yet", which Spring Data uses to choose insert. */
    @Version
    private Long version;

    @OneToMany(mappedBy = "profile", cascade = CascadeType.ALL, orphanRemoval = true)
    @OrderBy("position ASC")
    private List<AddressEntity> addresses = new ArrayList<>();

    protected UserProfileEntity() {
    }

    UserProfileEntity(UUID id, String keycloakId, Instant createdAt) {
        this.id = id;
        this.keycloakId = keycloakId;
        this.createdAt = createdAt;
    }

    UUID getId() { return id; }
    String getKeycloakId() { return keycloakId; }
    String getEmail() { return email; }
    void setEmail(String email) { this.email = email; }
    String getFullName() { return fullName; }
    void setFullName(String fullName) { this.fullName = fullName; }
    String getPhone() { return phone; }
    void setPhone(String phone) { this.phone = phone; }
    Role getRole() { return role; }
    void setRole(Role role) { this.role = role; }
    UUID getWorkplaceId() { return workplaceId; }
    void setWorkplaceId(UUID workplaceId) { this.workplaceId = workplaceId; }
    Instant getCreatedAt() { return createdAt; }
    Long getVersion() { return version; }
    List<AddressEntity> getAddresses() { return addresses; }
}
