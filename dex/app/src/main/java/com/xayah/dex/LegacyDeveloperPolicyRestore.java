package com.xayah.dex;

import android.content.ComponentName;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import java.lang.reflect.Field;

/** Recovery-only writer for v1231 journals; cannot disable verification. */
public final class LegacyDeveloperPolicyRestore {
    static Object installer() throws Exception {
        PackageInstaller pi = HiddenApiHelper.getContext().getPackageManager().getPackageInstaller();
        Field field = PackageInstaller.class.getDeclaredField("mInstaller");
        field.setAccessible(true);
        return field.get(pi);
    }
    static Object call(Object service, String method, Class<?>[] types, Object... args) throws Exception {
        return Class.forName("android.content.pm.IPackageInstaller").getMethod(method, types).invoke(service, args);
    }
    static int read(Object service, int user) throws Exception {
        int policy = ((Number) call(service, "getDeveloperVerificationPolicy", new Class<?>[]{int.class}, user)).intValue();
        if (policy < 0 || policy > 3) throw new IllegalStateException("unknown policy");
        return policy;
    }
    static ApplicationInfo provider(Object service, int user) throws Exception {
        ComponentName component = (ComponentName) call(service, "getDeveloperVerificationServiceProvider", new Class<?>[]{});
        if (component == null) throw new IllegalStateException("no verifier");
        PackageManager pm = HiddenApiHelper.getContext().getPackageManager();
        ApplicationInfo info = (ApplicationInfo) PackageManager.class
                .getMethod("getApplicationInfoAsUser", String.class, int.class, int.class)
                .invoke(pm, component.getPackageName(), 0, user);
        if (info.uid / 100000 != user || info.uid % 100000 < 10000 || info.dataDir == null)
            throw new IllegalStateException("verifier identity");
        return info;
    }
    public static void main(String[] args) {
        try {
            if (args.length != 3 || !args[0].matches("0|[1-9][0-9]{0,8}")
                    || !args[1].equals("0") || !args[2].matches("[1-3]")) throw new IllegalArgumentException();
            int user = Integer.parseInt(args[0]), expected = Integer.parseInt(args[1]), target = Integer.parseInt(args[2]);
            if (!HiddenApiBypassBridge.installExemptionsOnce()) throw new IllegalStateException("hidden api");
            HiddenApiHelper.initializeContext();
            Object service = installer();
            if (provider(service, user).uid != android.os.Process.myUid()) throw new SecurityException("verifier UID required");
            if (read(service, user) != expected) throw new IllegalStateException("policy changed");
            Object success = call(service, "setDeveloperVerificationPolicy", new Class<?>[]{int.class, int.class}, target, user);
            if (!Boolean.TRUE.equals(success) || read(service, user) != target) throw new IllegalStateException("policy readback");
            System.out.println("POLICY_SET " + user + " " + target);
            System.exit(0);
        } catch (Exception e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
            System.err.println("POLICY_SET_FAILED cause=" + cause.getClass().getSimpleName());
            System.exit(74);
        }
    }
}
