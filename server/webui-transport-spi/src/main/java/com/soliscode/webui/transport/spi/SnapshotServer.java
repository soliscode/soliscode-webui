package com.soliscode.webui.transport.spi;

/** Handle for a registered snapshot provider; close to deregister. */
public interface SnapshotServer extends AutoCloseable {

    @Override
    void close();
}
