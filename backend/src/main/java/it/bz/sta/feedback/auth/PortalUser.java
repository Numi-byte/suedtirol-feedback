package it.bz.sta.feedback.auth;

import java.util.UUID;

/** The signed-in portal account. Rights are evaluated by the database on every request. */
public record PortalUser(UUID id, String email, String displayName) {}
