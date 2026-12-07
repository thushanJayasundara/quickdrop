package com.quickdrop.bff.web;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Who is logged in, for the web app (show the name, hide buttons the user may not press).
 * Answered by the gateway itself; it is not forwarded to any service.
 */
@RestController
class MeController {

    record Me(String subject, String username, String name, String email, List<String> roles) {
    }

    @GetMapping("/api/me")
    Me me(@AuthenticationPrincipal OidcUser user) {
        List<String> roles = user.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .sorted()
                .toList();
        return new Me(user.getSubject(), user.getPreferredUsername(), user.getFullName(), user.getEmail(), roles);
    }
}
