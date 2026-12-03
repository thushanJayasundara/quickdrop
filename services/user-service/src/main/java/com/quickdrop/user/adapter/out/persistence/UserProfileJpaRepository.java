package com.quickdrop.user.adapter.out.persistence;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

interface UserProfileJpaRepository extends JpaRepository<UserProfileEntity, UUID> {

    @EntityGraph(attributePaths = "addresses")
    Optional<UserProfileEntity> findByKeycloakId(String keycloakId);

    @EntityGraph(attributePaths = "addresses")
    Optional<UserProfileEntity> findWithAddressesById(UUID id);
}
