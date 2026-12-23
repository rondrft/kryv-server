package kryv.server.web;

import java.util.UUID;

/** Who signed a request. Handlers take the account only from here, never from what was sent. */
public record Caller(UUID account, UUID device, UUID session) {}
