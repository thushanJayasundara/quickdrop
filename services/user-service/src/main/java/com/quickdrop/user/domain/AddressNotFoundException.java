package com.quickdrop.user.domain;

import java.util.UUID;

public class AddressNotFoundException extends RuntimeException {

    public AddressNotFoundException(UUID addressId) {
        super("Address " + addressId + " not found");
    }
}
