package com.quickdrop.notification.adapter.in.websocket;

import java.io.IOException;

/** One open connection that can receive messages (a WebSocket session in production). */
public interface Subscriber {

    String id();

    void send(String json) throws IOException;
}
