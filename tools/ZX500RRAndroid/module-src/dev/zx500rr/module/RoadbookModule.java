package dev.zx500rr.module;

import android.util.Log;

import io.github.libxposed.api.XposedModule;

/** An optional framework-load receipt for the Roadbook diagnostic. */
public final class RoadbookModule extends XposedModule {
    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        if (param.isSystemServer()) {
            log(Log.INFO, "ZX500RR-LSPosed", "500RR 路书模块已加载 · " + getFrameworkName()
                    + " " + getFrameworkVersion() + " · API " + getApiVersion());
        }
        detach();
    }
}
