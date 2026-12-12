package com.lib325.loader;

import com.lib325.Lib325Bootstrap;
import net.fabricmc.api.ClientModInitializer;

public final class Lib325Fabric implements ClientModInitializer {

    @Override
    public void onInitializeClient() {
        Lib325Bootstrap.initClient();
    }
}
