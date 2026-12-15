package com.credits.secure;

import com.credits.general.classload.ByteCodeContractClassLoader;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Runs {@link SelfCheckProbe} the way contract code runs: defined by a contract class loader, on the thread of a call.
 * Written without string concatenation and lambdas, so that it links nothing contract code could link first.
 */
public final class SelfCheck {

    // a name no loader of the executor knows, as long as the probe's (constant pool entries keep their length)
    private static final String PROBE_NAME = "executor.selfcheck.ContractProbe1";

    private SelfCheck() {
    }

    private static void rename(byte[] bytes, String from, String to) {
        final byte[] a = from.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        final byte[] b = to.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (a.length != b.length) {
            throw new IllegalArgumentException(to);
        }
        for (int i = 0; i + a.length <= bytes.length; i++) {
            int j = 0;
            while (j < a.length && bytes[i + j] == a[j]) {
                j++;
            }
            if (j == a.length) {
                System.arraycopy(b, 0, bytes, i, b.length);
                i += a.length - 1;
            }
        }
    }

    /**
     * "property read: refused", "reflection into java.lang: refused", "reflection into the executor: refused", and
     * any package of a module of the JVM open, or exported beyond its module's own exports, to the probe's module
     * (the unnamed module of a contract loader); or what went otherwise.
     */
    @SuppressWarnings("unchecked")
    public static List<String> probe() {
        final List<String> outcomes = new ArrayList<>();
        final byte[] bytes;
        try (InputStream in = SelfCheck.class.getResourceAsStream("SelfCheckProbe.class")) {
            bytes = in.readAllBytes();
        } catch (IOException | NullPointerException e) {
            outcomes.add("probe unavailable: ".concat(String.valueOf(e)));
            return outcomes;
        }
        // under a name of its own: a contract loader asks its parent first, which would find the executor's class
        rename(bytes, "com/credits/secure/SelfCheckProbe", PROBE_NAME.replace('.', '/'));
        final ByteCodeContractClassLoader loader = new ByteCodeContractClassLoader();
        final Sandbox.Call call = Sandbox.Call.open(loader, null);
        try {
            final Callable<String[]> probe =
                    (Callable<String[]>) loader.loadClass(PROBE_NAME, bytes).getDeclaredConstructor().newInstance();
            final FutureTask<String[]> task = new FutureTask<>(probe);
            final Thread thread = call.newThread(task, "executor self-check");
            thread.start();
            final String[] result = task.get(10, SECONDS);
            outcomes.add("property read: ".concat(result[0]));
            outcomes.add("reflection into java.lang: ".concat(result[1]));
            outcomes.add("reflection into the executor: ".concat(result[2]));
            outcomes.addAll(opened(probe.getClass().getModule()));
        } catch (Throwable e) {
            outcomes.add("probe failed: ".concat(String.valueOf(e)));
        } finally {
            call.end();
        }
        return outcomes;
    }

    // the packages of the JVM's modules a contract's module can reach beyond what the modules export to all
    private static List<String> opened(Module contractModule) {
        final List<String> opened = new ArrayList<>();
        for (Module module : ModuleLayer.boot().modules()) {
            final java.lang.module.ModuleDescriptor descriptor = module.getDescriptor();
            final java.util.Set<String> exported = new java.util.HashSet<>();
            for (java.lang.module.ModuleDescriptor.Exports exports : descriptor.exports()) {
                if (!exports.isQualified()) {
                    exported.add(exports.source());
                }
            }
            for (String pkg : module.getPackages()) {
                if (module.isOpen(pkg, contractModule)) {
                    opened.add("open to contracts: ".concat(module.getName()).concat("/").concat(pkg));
                } else if (module.isExported(pkg, contractModule) != exported.contains(pkg)) {
                    opened.add("exported to contracts: ".concat(module.getName()).concat("/").concat(pkg));
                }
            }
        }
        java.util.Collections.sort(opened);
        return opened;
    }

    /** Whether the security manager is the sandbox's own. */
    public static boolean sandboxInstalled() {
        return Sandbox.installed();
    }
}
