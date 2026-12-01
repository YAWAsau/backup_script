package com.xayah.dex;

import android.content.ContentResolver;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Root-only adapter for PackageInstaller's verification calls.
 * Adapted from vvb2060/PackageInstaller, BinderWrapper.java, Apache-2.0,
 * commit 4cee76e3eb7ce89c33338ab8462d5e7052c659b5.
 * Changes: existing root daemon instead of Shizuku, scoped batch settings,
 * feature detection, readback and structured failure/unknown results.
 */
public final class InstallVerification {
    private static final ReentrantLock GATE = new ReentrantLock();
    private static final Uri SETTINGS = Uri.parse("content://settings");
    private static Object installer;
    private static Class<?> installerInterface;
    private static ContentResolver resolver;
    private static int resolverUser = -1;

    static boolean accepts(String command) { return "installVerification".equals(command); }

    private static DisplayTimeoutSettings.Result result(int rc, String name, String body) {
        return new DisplayTimeoutSettings.Result(rc, name, body);
    }

    static boolean allowed(String namespace, String key) {
        return ("global".equals(namespace) && (
                "verifier_verify_adb_installs".equals(key) || "package_verifier_enable".equals(key)
                || "package_verifier_user_consent".equals(key) || "upload_apk_enable".equals(key)
                || "harmful_app_warning_on".equals(key)))
                || ("secure".equals(namespace) && ("install_non_market_apps".equals(key)
                || "enhanced_confirmation_states".equals(key)));
    }

    private static int decimal(String value) {
        if (!value.matches("0|[1-9][0-9]{0,8}")) throw new IllegalArgumentException("number");
        return Integer.parseInt(value);
    }

    private static Method method(String name, Class<?>... types) throws Exception {
        if (installer == null) {
            PackageInstaller pi = HiddenApiHelper.getContext().getPackageManager().getPackageInstaller();
            Field field = PackageInstaller.class.getDeclaredField("mInstaller");
            field.setAccessible(true);
            installer = field.get(pi);
            installerInterface = Class.forName("android.content.pm.IPackageInstaller");
        }
        try { return installerInterface.getMethod(name, types); }
        catch (NoSuchMethodException unavailable) { return null; }
    }

    private static DisplayTimeoutSettings.Result probe(int user) throws Exception {
        boolean developerApi = Build.VERSION.SDK_INT >= 37
                && method("getDeveloperVerificationPolicy", int.class) != null
                && method("getDeveloperVerificationServiceProvider") != null;
        int policy = -1, provider = -1;
        String reason = "ok";
        if (developerApi) {
            try {
                Method query = method("getDeveloperVerificationPolicy", int.class);
                if (query != null) policy = ((Number) query.invoke(installer, user)).intValue();
                else reason = "policy_api_unavailable";
            } catch (Exception e) { reason = "policy_query_unknown"; }
            try {
                Method query = method("getDeveloperVerificationServiceProvider");
                if (query != null) provider = query.invoke(installer) == null ? 0 : 1;
                else reason = "provider_api_unavailable";
            } catch (Exception e) { reason = "provider_query_unknown"; }
        }
        return result(0, "OK", "VERIFY_PLAN " + user + " "
                + "skip " // Reserved legacy UID-mode field; no per-session UID API.
                + InstallVerificationPolicy.developer(Build.VERSION.SDK_INT, developerApi, policy, provider)
                + " " + policy + " " + provider + " " + reason + "\n");
    }

    static String status(int user) {
        if (user < 0) return "unknown";
        if (Build.VERSION.SDK_INT < 37) return "unsupported";
        if (!GATE.tryLock()) return "unknown";
        try {
            String[] plan = probe(user).body.trim().split(" ");
            if (plan.length != 7) return "unknown";
            if ("required".equals(plan[3])) return "required";
            if ("skip".equals(plan[3]) && ("0".equals(plan[4]) || "0".equals(plan[5]))) return "inactive";
            return "unknown";
        } catch (Exception e) { return "unknown"; }
        finally { GATE.unlock(); }
    }

    static DisplayTimeoutSettings.Result run(byte[] body) {
        if (android.os.Process.myUid() != 0) return result(2, "ROOT_REQUIRED", "");
        String[] args = new String(body, StandardCharsets.UTF_8).split("\n", -1);
        if (body.length > 2048 || args.length < 3 || !args[args.length - 1].isEmpty())
            return result(2, "BAD_REQUEST", "");
        String op = args[0];
        int user = 0, uid = 0;
        try {
            switch (op) {
                case "policy-end":
                    if (args.length != 4) throw new IllegalArgumentException();
                    user = decimal(args[1]); uid = decimal(args[2]);
                    if(uid<=1)throw new IllegalArgumentException();
                    break;
                case "probe":
                    if (args.length != 3) throw new IllegalArgumentException();
                    user = decimal(args[1]);
                    break;
                case "get": case "set":
                    if (args.length != (op.equals("set") ? 6 : 5)) throw new IllegalArgumentException();
                    user = decimal(args[1]);
                    if (!allowed(args[2], args[3])) throw new IllegalArgumentException();
                    if (op.equals("set") && !args[4].matches("null|-?[0-9]{1,10}")) throw new IllegalArgumentException();
                    break;
                case "developer": case "clear":
                    if (args.length != 3) throw new IllegalArgumentException();
                    if (!args[1].matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+") || args[1].length() > 255)
                        throw new IllegalArgumentException();
                    break;
                default: throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException e) { return result(2, "BAD_REQUEST", ""); }
        if (!GATE.tryLock()) return result(75, "BUSY", "");
        boolean attempted = false;
        try {
            if (!HiddenApiBypassBridge.installExemptionsOnce()) return result(69, "UNAVAILABLE", "");
            if (op.equals("probe")) {
                try { LegacyDeveloperPolicyRecovery.recoverStale(user); }
                catch(Exception recovery) { return result(74,"UNKNOWN","VERIFY_POLICY recovery=pending cause="+recovery.getClass().getSimpleName()+"\n"); }
                return probe(user);
            }
            if(op.equals("policy-end")) {
                attempted=true;
                LegacyDeveloperPolicyRecovery.recoverStale(user);
                return result(0,"OK","VERIFY_POLICY op="+op+" user="+user+" owner="+uid+"\n");
            }
            if (op.equals("get") || op.equals("set")) {
                if (resolver == null || resolverUser != user) {
                    resolver = new FakeContext(HiddenApiHelper.getContext(), true, user, false).getContentResolver();
                    resolverUser = user;
                }
                Bundle extras = new Bundle();
                extras.putInt("_user", user);
                if (op.equals("set")) {
                    extras.putString("value", args[4].equals("null") ? null : args[4]);
                    attempted = true;
                    resolver.call(SETTINGS, "PUT_" + args[2], args[3], extras);
                    extras.remove("value");
                }
                Bundle reply = resolver.call(SETTINGS, "GET_" + args[2], args[3], extras);
                if (reply == null) throw new IllegalStateException("missing reply");
                String value = reply.getString("value");
                value = value == null ? "null" : value;
                if (!value.matches("null|-?[0-9]{1,10}") || (attempted && !value.equals(args[4])))
                    return result(74, "UNKNOWN", "VERIFY_SETTING readback=failed\n");
                return result(0, "OK", value + "\n");
            }
            Method developer = Build.VERSION.SDK_INT >= 37
                    ? method(op.equals("clear") ? "clearDeveloperVerificationExperiment" : "addDeveloperVerificationExperiment",
                        op.equals("clear") ? new Class<?>[]{String.class} : new Class<?>[]{String.class,int.class,int[].class})
                    : null;
            if(op.equals("developer") && (developer==null || method("clearDeveloperVerificationExperiment",String.class)==null))
                return result(69,"UNAVAILABLE","VERIFY_API op=developer cause=unsupported\n");
            if (developer != null) {
                attempted = true;
                if(op.equals("clear"))developer.invoke(installer, args[1]);
                else developer.invoke(installer,args[1],3,new int[]{1});
            }
            return result(0, "OK", "VERIFY_API op=" + op + " package=" + args[1]
                    + " developer=" + (developer == null ? "unsupported" : "applied") + "\n");
        } catch (Exception e) {
            resolver = null; resolverUser = -1; installer = null;
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null ? e.getCause() : e;
            return result(attempted ? 74 : 69, attempted ? "UNKNOWN" : "UNAVAILABLE",
                    "VERIFY_API op=" + op + " cause=" + cause.getClass().getSimpleName() + "\n");
        } finally { GATE.unlock(); }
    }

    /** Isolated diagnostics and API-only recovery entry point. */
    public static void main(String[] args) throws Exception {
        HiddenApiBypassBridge.installExemptionsOnce();
        HiddenApiHelper.initializeContext();
        DisplayTimeoutSettings.Result reply = run((String.join("\n", args) + "\n").getBytes(StandardCharsets.UTF_8));
        System.out.print(reply.body);
        System.err.println("RESULT " + reply.rc + " " + reply.name);
        System.exit(reply.rc);
    }
}
