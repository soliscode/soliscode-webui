package com.soliscode.webui.transport.spi;

import java.util.Set;

/** UI-server-side demand signaling: declares the demanded table set (idempotent, full-set). */
public interface DemandPublisher extends AutoCloseable {

    void demand(Set<String> tableIds);

    @Override
    void close();
}
