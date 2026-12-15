package com.credits;

import com.credits.general.util.Utils;
import com.credits.ioc.CEServerModule;
import com.credits.secure.SelfCheck;
import com.credits.thrift.ContractExecutorServer;
import dagger.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Singleton;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.credits.utils.Constants.UNCONFINED_JVM;

public class ExecutorApp {
    private final static Logger logger = LoggerFactory.getLogger(ExecutorApp.class);

    @Singleton
    @Component(modules = CEServerModule.class)
    interface ContractExecutorServerBuilder {
        ContractExecutorServer getContractExecutorServer();
    }


    public static void main(String... args) {
        logger.info("JDK {} {} ({})", System.getProperty("java.vendor"), System.getProperty("java.runtime.version"),
                    System.getProperty("java.home"));
        refuse(unconfinedJvm());
        // What the JDK and the libraries have set up before the first contract runs decides some contract results,
        // so it must be the same on every executor, and as on build 1518:
        // - the networking classes (InetAddress) are set up by the Thrift server, before any call;
        // - the shared pool of the libraries (Utils.threadPool) is created here, before the security manager, so
        //   that its threads belong to the executor and not to the first call that happens to use it;
        // - the common ForkJoinPool is left alone: contract code cannot start its workers, as on 1518, where the
        //   outcome also depends on the number of cores;
        // - the security providers are set up by their first use: the executor's first serialization of a class
        //   with no serialVersionUID (outside the sandbox), or contract code (MessageDigest) if it comes first, where
        //   their set-up is denied for good; the same order as on 1518. ObjectStreamClass is likewise set up outside
        //   the sandbox: the (de)serialization of states must stay outside it, or it cannot start.
        Objects.requireNonNull(Utils.threadPool);
        final var CEServer = DaggerExecutorApp_ContractExecutorServerBuilder.builder().build().getContractExecutorServer();
        // the sandbox is in place now: contract-like code must be refused what contracts are refused
        List<String> sandbox;
        try {
            sandbox = unconfinedSandbox();
        } catch (Throwable e) {
            sandbox = List.of("the self-check failed: ".concat(String.valueOf(e)));
        }
        refuse(sandbox);
        CEServer.start();
    }

    // The executor serves only in the JVM set-up its sandbox relies on: a JDK from 11 to 17, its own code in its
    // module, no reflective access into the JDK's packages (--illegal-access=deny), no jdk.unsupported module
    // (sun.misc.Unsafe), the JDK modules contracts use; and, once the sandbox is installed, a probe of contract code
    // that is refused (see unconfinedSandbox).
    // Started any other way (e.g. java -jar), it exits before it serves.
    private static void refuse(List<String> missing) {
        if (!missing.isEmpty()) {
            final String reasons = String.join("; ", missing);
            logger.error("the executor does not serve: {}", reasons);
            System.err.println("the executor does not serve: ".concat(reasons));
            System.exit(UNCONFINED_JVM);
        }
    }

    // what the JVM lacks of the set-up above; empty when it has it all
    public static List<String> unconfinedJvm() {
        final List<String> missing = new ArrayList<>();
        final int feature = Runtime.version().feature();
        if (feature < 11 || feature > 17) {
            missing.add("the JDK is ".concat(String.valueOf(feature)).concat(", 11 to 17 expected"));
        }
        if (!ExecutorApp.class.getModule().isNamed()) {
            missing.add("the executor runs outside its module");
        } else if (ExecutorApp.class.getModule().getDescriptor().isAutomatic()) {
            missing.add("the executor runs as an automatic module (its jar with dependencies is on the module path)");
        }
        if (Object.class.getModule().isOpen("java.lang", ClassLoader.getSystemClassLoader().getUnnamedModule())) {
            missing.add("the JDK's packages are open to the class path (--illegal-access=deny is missing)");
        }
        if (ModuleLayer.boot().findModule("jdk.unsupported").isPresent()) {
            missing.add("the module jdk.unsupported is present (--limit-modules without it is missing)");
        }
        // modules contract code links to on mainnet (gson needs java.sql): without them results would change
        for (String module : List.of("java.sql", "java.net.http")) {
            if (ModuleLayer.boot().findModule(module).isEmpty()) {
                missing.add("the module " + module + " is missing (--add-modules ALL-DEFAULT is missing)");
            }
        }
        return missing;
    }

    // what the sandbox fails to refuse, once installed: its own security manager must be in place, and a class of a
    // contract loader run on the thread of a call may neither read a property nor reach into java.lang or the
    // executor by reflection, and no package of the JVM may be open, or exported beyond its module's exports, to it
    public static List<String> unconfinedSandbox() {
        final List<String> missing = new ArrayList<>();
        if (!SelfCheck.sandboxInstalled()) {
            missing.add("the security manager is not the sandbox's");
            return missing;
        }
        final List<String> outcomes = SelfCheck.probe();
        logger.info("sandbox self-check: {}", String.join(", ", outcomes));
        if (!outcomes.equals(List.of("property read: refused", "reflection into java.lang: refused", "reflection into the executor: refused"))) {
            missing.add("contract code is not refused: ".concat(String.join(", ", outcomes)));
        }
        return missing;
    }
}
