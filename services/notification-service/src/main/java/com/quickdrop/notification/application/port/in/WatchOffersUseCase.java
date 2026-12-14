package com.quickdrop.notification.application.port.in;

import com.quickdrop.notification.domain.Viewer;

/** Who may receive offers on a connection, and whose. */
public interface WatchOffersUseCase {

    /**
     * The courier id whose offers this caller receives: always their own (the token's subject).
     *
     * @throws com.quickdrop.notification.application.ForbiddenOperationException if the caller is not a courier
     */
    String offersFor(Viewer viewer);
}
