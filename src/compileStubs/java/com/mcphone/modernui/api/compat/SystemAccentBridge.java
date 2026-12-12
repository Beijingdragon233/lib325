package com.mcphone.modernui.api.compat;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Compile & test stub matching mcphone-modern-ui's SystemAccentBridge contract (never packaged into output JAR). */
public final class SystemAccentBridge {
    private static final List<SystemAccentProvider> PROVIDERS = new CopyOnWriteArrayList<>();

    private SystemAccentBridge() {}

    public static void registerProvider(SystemAccentProvider provider) {
        if (provider != null) {
            PROVIDERS.add(provider);
        }
    }

    public static void refreshAsync() {
        // no-op in compile stub
    }

    public static List<SystemAccentProvider> registeredStubProviders() {
        return List.copyOf(PROVIDERS);
    }

    public static void clearStubProviders() {
        PROVIDERS.clear();
    }
}
