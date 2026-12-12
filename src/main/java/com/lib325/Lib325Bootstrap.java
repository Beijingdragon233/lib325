package com.lib325;

import com.lib325.api.Lib325Api;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 325的神秘妙妙库（{@code lib325}）统一客户端启动入口。
 *
 * <p>采用软探测按需挂载：各模组适配器仅在目标模组存在时才会被加载与注册，
 * 未安装目标模组或在专用服务端环境中静默跳过，绝不抛出 {@link NoClassDefFoundError}。</p>
 */
public final class Lib325Bootstrap {

    public static final String MOD_ID = Lib325Api.MOD_ID;

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);

    private Lib325Bootstrap() {}

    /**
     * 供 Forge / NeoForge 通用 {@code @Mod} 入口调用：仅在客户端环境执行初始化，专用服务端自动跳过。
     */
    public static void initClientIfPresent() {
        if (!classExists("net.minecraft.client.Minecraft")) {
            return;
        }
        initClient();
    }

    /**
     * 供 Fabric 客户端入口或测试直接调用：预热系统能力并挂载所有检测到的模组适配器。
     */
    public static void initClient() {
        if (!INITIALIZED.compareAndSet(false, true)) {
            return;
        }
        registerModernUiAdapter();
        // 后续其他模组的软适配器可在此按需追加
    }

    private static void registerModernUiAdapter() {
        if (!classExists("com.mcphone.modernui.api.compat.SystemAccentBridge")
                || !classExists("com.mcphone.modernui.api.compat.SystemAccentProvider")) {
            return;
        }
        try {
            com.lib325.compat.modernui.ModernUiAccentRegistrar.register();
        } catch (Throwable ignored) {
            // 宿主版本过旧（尚未包含 SystemAccentProvider SPI）时静默降级
        }
    }

    private static boolean classExists(String className) {
        try {
            Class.forName(className, false, Lib325Bootstrap.class.getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }
}
