package com.soliscode.webui.view;

/**
 * Receiver of a view's {@link ViewDelta} stream — implemented by the Conflation Scheduler in
 * production (view-engine.md). One sink per subscription.
 */
@FunctionalInterface
public interface ViewDeltaSink {

    void onViewDelta(ViewDelta delta);
}
