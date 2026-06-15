package com.soliscode.webui.datasource.spi;

/** Handle for an active SUBSCRIBE stream; {@link #close()} stops delivery and releases resources. */
public interface Subscription extends AutoCloseable {

    @Override
    void close();
}
