package io.netbird.client.tool;

import io.netbird.gomobile.android.Android;
import io.netbird.gomobile.android.EnvList;

public class EnvVarPackager {
    public static EnvList getEnvironmentVariables(Preferences preferences) {
        var envList = new EnvList();

        envList.put(Android.getEnvKeyNBForceRelay(), String.valueOf(preferences.isConnectionForceRelayed()));

        // The pinned core reads this at call time, so a build that did not
        // recompile the Go library can still point update checks at its own
        // release manifest once the engine has started.
        if (!BuildConfig.CLOINK_RELEASE_API_URL.isEmpty()) {
            envList.put("CLOINK_RELEASE_API_URL", BuildConfig.CLOINK_RELEASE_API_URL);
        }

        return envList;
    }
}
