package com.lib325.loader;

import com.lib325.Lib325Bootstrap;
import net.neoforged.fml.common.Mod;

@Mod(Lib325Bootstrap.MOD_ID)
public final class Lib325NeoForge {

    public Lib325NeoForge() {
        Lib325Bootstrap.initClientIfPresent();
    }
}
