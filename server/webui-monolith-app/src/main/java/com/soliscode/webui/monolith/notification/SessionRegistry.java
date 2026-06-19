package com.soliscode.webui.monolith.notification;

import java.util.Collection;

/** The set of connected sessions the fan-out resolves an audience against (adapts SessionManager). */
public interface SessionRegistry {
    Collection<SessionView> sessions();
}
