package com.quickdrop.user.adapter.in.web;

import com.quickdrop.user.domain.Address;
import com.quickdrop.user.domain.Role;
import com.quickdrop.user.domain.UserProfile;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** Request and response bodies. Kept apart from the domain so the API can change without touching rules. */
final class ProfileDtos {

    private ProfileDtos() {
    }

    record UpdateContactRequest(
            @NotBlank @Size(max = 100) String fullName,
            @Size(max = 20) String phone) {
    }

    record AddAddressRequest(
            @NotBlank @Size(max = 40) String label,
            @NotBlank @Size(max = 120) String street,
            @NotBlank @Size(max = 10) String postalCode,
            @NotBlank @Size(max = 60) String city,
            @DecimalMin("-90") @DecimalMax("90") Double lat,
            @DecimalMin("-180") @DecimalMax("180") Double lng,
            boolean makeDefault) {
    }

    record AssignWorkplaceRequest(@NotNull UUID workplaceId) {
    }

    record AddressResponse(UUID id, String label, String street, String postalCode, String city,
                           Double lat, Double lng, boolean isDefault) {

        static AddressResponse from(Address a) {
            return new AddressResponse(a.id(), a.label(), a.street(), a.postalCode(), a.city(),
                    a.lat(), a.lng(), a.isDefault());
        }
    }

    record ProfileResponse(UUID id, String email, String fullName, String phone, Role role,
                           UUID workplaceId, Instant createdAt, List<AddressResponse> addresses) {

        static ProfileResponse from(UserProfile p) {
            return new ProfileResponse(p.id(), p.email(), p.fullName(), p.phone(), p.role(),
                    p.workplaceId(), p.createdAt(),
                    p.addresses().stream().map(AddressResponse::from).toList());
        }
    }
}
