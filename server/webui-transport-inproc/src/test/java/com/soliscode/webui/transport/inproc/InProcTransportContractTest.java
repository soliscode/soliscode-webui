/*
 * Copyright 2025 Evan Bergstrom
 * SPDX-License-Identifier: Apache-2.0
 */

package com.soliscode.webui.transport.inproc;

import com.soliscode.webui.transport.contract.AbstractTransportContractTest;
import com.soliscode.webui.transport.spi.Transport;

/** Runs the shared transport contract suite against the in-process implementation. */
final class InProcTransportContractTest extends AbstractTransportContractTest {

    @Override
    protected Transport newTransport() {
        return new InProcTransport();
    }
}
