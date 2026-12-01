package com.xayah.dex;

/** Read-only policy decisions. Unknown always retains the ordinary install path. */
final class InstallVerificationPolicy {
    static String developer(int sdk, boolean methodsAvailable, int policy, int provider) {
        if (sdk < 37 || !methodsAvailable || policy == 0 || provider == 0) return "skip";
        return policy >= 1 && policy <= 3 && provider == 1 ? "required" : "unknown";
    }
}
