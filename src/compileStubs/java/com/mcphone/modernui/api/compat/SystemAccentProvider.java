package com.mcphone.modernui.api.compat;

@FunctionalInterface
public interface SystemAccentProvider {
    SystemAccentData detect();

    default String id() {
        return getClass().getName();
    }

    default int priority() {
        return 0;
    }
}
