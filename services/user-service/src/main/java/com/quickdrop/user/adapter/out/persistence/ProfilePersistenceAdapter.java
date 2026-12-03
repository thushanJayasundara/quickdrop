package com.quickdrop.user.adapter.out.persistence;

import com.quickdrop.user.application.port.out.ProfileRepository;
import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.UserProfile;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Maps between the domain aggregate and JPA entities. The domain never sees JPA.
 *
 * <p>Concurrency: the profile and its addresses are one aggregate, so the profile's @Version
 * protects all of it. Every save of an existing profile bumps the version, even when only an
 * address changed. Without that, two parallel "add address" requests on a profile with 4
 * addresses could both pass the "max 5" check and leave 6.
 */
@Component
class ProfilePersistenceAdapter implements ProfileRepository {

    private final UserProfileJpaRepository jpa;
    private final EntityManager entityManager;

    ProfilePersistenceAdapter(UserProfileJpaRepository jpa, EntityManager entityManager) {
        this.jpa = jpa;
        this.entityManager = entityManager;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UserProfile> findByKeycloakId(String keycloakId) {
        return jpa.findByKeycloakId(keycloakId).map(ProfilePersistenceAdapter::toDomain);
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<UserProfile> findById(UUID id) {
        return jpa.findWithAddressesById(id).map(ProfilePersistenceAdapter::toDomain);
    }

    @Override
    @Transactional
    public UserProfile save(UserProfile profile) {
        UserProfileEntity entity = jpa.findWithAddressesById(profile.id()).orElse(null);
        if (entity == null) {
            entity = new UserProfileEntity(profile.id(), profile.keycloakId(), profile.createdAt());
        } else {
            entityManager.lock(entity, LockModeType.OPTIMISTIC_FORCE_INCREMENT);
        }

        entity.setEmail(profile.email());
        entity.setFullName(profile.fullName());
        entity.setPhone(profile.phone());
        entity.setRole(profile.role());
        entity.setWorkplaceId(profile.workplaceId());
        syncAddresses(entity, profile.addresses());

        return toDomain(jpa.saveAndFlush(entity));
    }

    private static void syncAddresses(UserProfileEntity entity, List<Address> addresses) {
        Map<UUID, AddressEntity> existing = new HashMap<>();
        entity.getAddresses().forEach(a -> existing.put(a.getId(), a));

        entity.getAddresses().removeIf(a -> addresses.stream().noneMatch(d -> d.id().equals(a.getId())));

        for (int i = 0; i < addresses.size(); i++) {
            Address source = addresses.get(i);
            AddressEntity target = existing.get(source.id());
            if (target == null) {
                target = new AddressEntity(source.id(), entity);
                entity.getAddresses().add(target);
            }
            target.setLabel(source.label());
            target.setStreet(source.street());
            target.setPostalCode(source.postalCode());
            target.setCity(source.city());
            target.setLat(source.lat());
            target.setLng(source.lng());
            target.setDefaultAddress(source.isDefault());
            target.setPosition(i);
        }
    }

    private static UserProfile toDomain(UserProfileEntity e) {
        List<Address> addresses = e.getAddresses().stream()
                .sorted((a, b) -> Integer.compare(a.getPosition(), b.getPosition()))
                .map(a -> Address.restore(a.getId(), a.getLabel(), a.getStreet(), a.getPostalCode(), a.getCity(),
                        a.getLat(), a.getLng(), a.isDefaultAddress()))
                .toList();
        return UserProfile.restore(e.getId(), e.getKeycloakId(), e.getEmail(), e.getFullName(), e.getPhone(),
                e.getRole(), e.getWorkplaceId(), e.getCreatedAt(), addresses);
    }
}
