/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.test.transport;

import com.soliscode.webui.transport.spi.Transport;

/** The kit passes a conformant transport. */
final class ReferenceTransportTckTest extends AbstractTransportTck {

    @Override
    protected Transport newTransport() {
        return new ReferenceTransport();
    }
}
