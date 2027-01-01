// SPDX-License-Identifier: Apache-2.0
package com.helix.agent.jmx;

public interface EngineControlMBean {
    long getUptimeMillis();
    int getActiveLoadersCount();
    long getTotalAllocations();
    void clearCache();
    void triggerGC();
}
