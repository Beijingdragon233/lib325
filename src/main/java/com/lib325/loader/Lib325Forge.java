package com.lib325.loader;

import com.lib325.Lib325Bootstrap;
import net.minecraftforge.fml.common.Mod;

@Mod(Lib325Bootstrap.MOD_ID)
public final class Lib325Forge {

    public Lib325Forge() {
        Lib325Bootstrap.initClientIfPresent();
    }
}
