package com.xayah.dex;

public final class InstallVerificationPolicyTest {
    private static void expect(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError(expected + " != " + actual);
    }
    public static void main(String[] args) {
        expect("skip", InstallVerificationPolicy.developer(36, true, 3, 1));
        expect("skip", InstallVerificationPolicy.developer(37, false, 3, 1));
        expect("skip", InstallVerificationPolicy.developer(37, true, 0, 1));
        expect("skip", InstallVerificationPolicy.developer(37, true, 0, -1));
        expect("skip", InstallVerificationPolicy.developer(37, true, 3, 0));
        for (int policy = 1; policy <= 3; policy++) {
            expect("required", InstallVerificationPolicy.developer(37, true, policy, 1));
        }
        expect("unknown", InstallVerificationPolicy.developer(37, true, -1, 1));
        expect("unknown", InstallVerificationPolicy.developer(37, true, 4, 1));
        expect("unknown", InstallVerificationPolicy.developer(37, true, 3, -1));
        System.out.println("PASS 11 verification policy cases");
    }
}
