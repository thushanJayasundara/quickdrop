package com.quickdrop.user.adapter.in.web;

import com.quickdrop.user.adapter.in.web.ProfileDtos.AddAddressRequest;
import com.quickdrop.user.adapter.in.web.ProfileDtos.AddressResponse;
import com.quickdrop.user.adapter.in.web.ProfileDtos.AssignWorkplaceRequest;
import com.quickdrop.user.adapter.in.web.ProfileDtos.ProfileResponse;
import com.quickdrop.user.adapter.in.web.ProfileDtos.UpdateContactRequest;
import com.quickdrop.user.application.port.in.ManageProfileUseCase;
import com.quickdrop.user.application.port.in.ManageProfileUseCase.AddAddressCommand;
import com.quickdrop.user.application.port.in.ManageProfileUseCase.UpdateContactCommand;
import com.quickdrop.user.domain.Address;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.support.ServletUriComponentsBuilder;

import java.net.URI;
import java.util.UUID;

@RestController
@RequestMapping("/api/users")
class ProfileController {

    private final ManageProfileUseCase profiles;
    private final CurrentUserMapper currentUser;

    ProfileController(ManageProfileUseCase profiles, CurrentUserMapper currentUser) {
        this.profiles = profiles;
        this.currentUser = currentUser;
    }

    @GetMapping("/me")
    ProfileResponse me(@AuthenticationPrincipal Jwt jwt) {
        return ProfileResponse.from(profiles.getOrRegister(currentUser.from(jwt)));
    }

    @PutMapping("/me")
    ProfileResponse updateMe(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody UpdateContactRequest body) {
        return ProfileResponse.from(profiles.updateContact(currentUser.from(jwt),
                new UpdateContactCommand(body.fullName(), body.phone())));
    }

    @PostMapping("/me/addresses")
    ResponseEntity<AddressResponse> addAddress(@AuthenticationPrincipal Jwt jwt,
                                               @Valid @RequestBody AddAddressRequest body) {
        Address address = profiles.addAddress(currentUser.from(jwt), new AddAddressCommand(
                body.label(), body.street(), body.postalCode(), body.city(), body.lat(), body.lng(), body.makeDefault()));
        // 201 + Location header: "created, and this is where it lives". Built from the incoming
        // request URL, so it stays correct if the path or gateway prefix changes.
        URI location = ServletUriComponentsBuilder.fromCurrentRequest()
                .path("/{addressId}")
                .buildAndExpand(address.id())
                .toUri();
        return ResponseEntity.created(location).body(AddressResponse.from(address));
    }

    @GetMapping("/me/addresses/{addressId}")
    AddressResponse getAddress(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID addressId) {
        return AddressResponse.from(profiles.getAddress(currentUser.from(jwt), addressId));
    }

    @DeleteMapping("/me/addresses/{addressId}")
    ResponseEntity<Void> removeAddress(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID addressId) {
        profiles.removeAddress(currentUser.from(jwt), addressId);
        return ResponseEntity.noContent().build();
    }

    @PutMapping("/me/addresses/{addressId}/default")
    ProfileResponse setDefaultAddress(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID addressId) {
        return ProfileResponse.from(profiles.setDefaultAddress(currentUser.from(jwt), addressId));
    }

    @GetMapping("/{profileId}")
    ProfileResponse byId(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID profileId) {
        return ProfileResponse.from(profiles.getById(currentUser.from(jwt), profileId));
    }

    @PutMapping("/{profileId}/workplace")
    ProfileResponse assignWorkplace(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID profileId,
                                    @Valid @RequestBody AssignWorkplaceRequest body) {
        return ProfileResponse.from(profiles.assignWorkplace(currentUser.from(jwt), profileId, body.workplaceId()));
    }
}
