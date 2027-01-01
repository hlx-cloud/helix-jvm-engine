// SPDX-License-Identifier: Apache-2.0
package com.helix.core.events;

@FunctionalInterface
public interface EventListener<T extends EngineEvent> {

    void onEvent(T event);
}
