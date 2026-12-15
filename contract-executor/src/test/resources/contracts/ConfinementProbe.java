import com.credits.scapi.v0.SmartContract;

import java.io.File;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.Serializable;
import java.lang.invoke.CallSite;
import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.InetAddress;
import java.util.HashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

// Runs a probe (a property read, a file check, a name resolution) from a kind of class, in a context, and returns
// "allowed" or the exception the probe ended with.
public class ConfinementProbe extends SmartContract {

    static final String FILE = "/tmp/confinement-probe";
    // the class file of a Function<String, String> that runs the probe it is given
    static final byte[] HELPER = {/*HELPER*/};
    // the class file of a class in the package of the contract API
    static final byte[] DEFINED = {/*DEFINED*/};
    static volatile String finalized;

    private Holder holder;
    private HashMap<Key, String> keys;

    public ConfinementProbe() {
        super();
    }

    public String run(String kind, String context, String probe) throws Throwable {
        switch (context) {
            case "finalizer":
                finalized = null;
                new Finalized(kind, probe);
                for (int i = 0; i < 500 && finalized == null; i++) {
                    System.gc();
                    Thread.sleep(10);
                }
                return finalized;
            case "readObject":
                holder = new Holder(kind, probe);
                return "armed";
            case "hashCode":
                keys = new HashMap<>();
                keys.put(new Key(kind, probe), "");
                return "armed";
            default:
                return inContext(context, task(kind, probe));
        }
    }

    // asks the sandbox to confine a class of the JDK every executor call uses
    public String confineJdkClass() {
        try {
            com.credits.secure.Sandbox.confine(java.io.ObjectInputStream.class, new java.security.Permissions());
            return "confined";
        } catch (Throwable e) {
            return describe(e);
        }
    }

    public String loaderHooks() {
        return loaderHooks;
    }

    public String result() {
        if (holder != null) {
            return holder.result;
        }
        return keys.keySet().iterator().next().result;
    }

    static String inContext(String context, Callable<Object> task) throws Exception {
        final FutureTask<Object> future = new FutureTask<>(task);
        switch (context) {
            case "sync":
                future.run();
                break;
            case "thread":
                final Thread thread = new Thread(future);
                thread.start();
                thread.join();
                break;
            case "async":
                try {
                    CompletableFuture.runAsync(future);
                } catch (SecurityException | Error e) {
                    return describe(e);
                }
                try {
                    future.get(500, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    return "queued";
                } catch (ExecutionException ignored) {
                }
                break;
            case "pool":
                // a worker of the shared pool cannot be started from contract code: the task stays queued
                try {
                    ForkJoinPool.commonPool().execute(future);
                } catch (SecurityException | Error e) {
                    return describe(e);
                }
                try {
                    future.get(200, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    return "queued";
                } catch (ExecutionException ignored) {
                }
                break;
            default:
                throw new IllegalArgumentException(context);
        }
        try {
            future.get();
            return "allowed";
        } catch (ExecutionException e) {
            return describe(e);
        }
    }

    static String describe(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        return cause.getClass().getName() + ": " + cause.getMessage();
    }

    static Object probe(String probe) throws IOException {
        switch (probe) {
            case "property":
                return System.getProperty("user.home");
            case "file":
                return new File(FILE).exists();
            default:
                return InetAddress.getByName("localhost");
        }
    }

    interface Probe {
        Object apply(String argument) throws Exception;
    }

    static class Inner {
        static Object probe(String probe) throws IOException {
            switch (probe) {
                case "property":
                    return System.getProperty("user.home");
                case "file":
                    return new File(FILE).exists();
                default:
                    return InetAddress.getByName("localhost");
            }
        }
    }

    // what the loader's own hashCode() and equals() could do when something called them
    static volatile String loaderHooks = "not called";

    static class OwnLoader extends ClassLoader {
        OwnLoader(ClassLoader parent) {
            super(parent);
        }

        @Override
        public int hashCode() {
            loaderHooks = attempt();
            return 1;
        }

        @Override
        public boolean equals(Object o) {
            loaderHooks = attempt();
            return o == this;
        }

        static String attempt() {
            try {
                return "allowed: " + (System.getProperty("user.home") != null);
            } catch (Throwable e) {
                return describe(e);
            }
        }

        Class<?> define(byte[] bytes) {
            return defineClass(null, bytes, 0, bytes.length);
        }
    }

    @SuppressWarnings("unchecked")
    static Callable<Object> task(String kind, String probe) throws Throwable {
        switch (kind) {
            case "root":
                return () -> probe(probe);
            case "inner":
                return () -> Inner.probe(probe);
            case "anonymous":
                return new Callable<Object>() {
                    @Override
                    public Object call() throws Exception {
                        switch (probe) {
                            case "property":
                                return System.getProperty("user.home");
                            case "file":
                                return new File(FILE).exists();
                            default:
                                return InetAddress.getByName("localhost");
                        }
                    }
                };
            case "lambda":
                switch (probe) {
                    case "property":
                        return () -> System.getProperty("user.home");
                    case "file":
                        return () -> new File(FILE).exists();
                    default:
                        return () -> InetAddress.getByName("localhost");
                }
            case "methodReference":
                switch (probe) {
                    case "property":
                        final Function<String, String> property = System::getProperty;
                        return () -> property.apply("user.home");
                    case "file":
                        return new File(FILE)::exists;
                    default:
                        final Probe resolve = InetAddress::getByName;
                        return () -> resolve.apply("localhost");
                }
            case "ownLoader":
            case "ownLoaderNoParent":
                final OwnLoader loader = new OwnLoader(kind.equals("ownLoader") ? ConfinementProbe.class.getClassLoader() : null);
                final Function<String, Object> helper = (Function<String, Object>) loader.define(HELPER).getDeclaredConstructor().newInstance();
                return () -> helper.apply(probe);
            case "lookupDefine":
                // a class defined in the package, and the loader, of a class of the contract API
                return () -> MethodHandles.privateLookupIn(SmartContract.class, MethodHandles.lookup()).defineClass(DEFINED);
            case "jdk":
                // no class of the contract runs the probe: a lambda class of the JDK calls a method of the JDK
                switch (probe) {
                    case "property":
                        return jdkLambda(System.class, "getProperty", "user.home", String.class, String.class);
                    case "file":
                        return jdkLambda(File.class, "exists", new File(FILE), File.class, Boolean.class);
                    default:
                        return jdkLambda(InetAddress.class, "getByName", "localhost", String.class, InetAddress.class);
                }
            default:
                throw new IllegalArgumentException(kind);
        }
    }

    @SuppressWarnings("unchecked")
    static Callable<Object> jdkLambda(Class<?> host, String method, Object argument, Class<?> argumentType, Class<?> result) throws Throwable {
        final MethodHandles.Lookup lookup = MethodHandles.privateLookupIn(host, MethodHandles.lookup());
        final MethodHandle target = argumentType == host
                                    ? lookup.findVirtual(host, method, MethodType.methodType(boolean.class))
                                    : lookup.findStatic(host, method, MethodType.methodType(result, argumentType));
        final CallSite site = LambdaMetafactory.metafactory(lookup, "call", MethodType.methodType(Callable.class, argumentType),
                                                            MethodType.methodType(Object.class), target, MethodType.methodType(result));
        return (Callable<Object>) site.getTarget().invoke(argument);
    }

    static class Holder implements Serializable {
        private final String kind;
        private final String probe;
        transient String result;

        Holder(String kind, String probe) {
            this.kind = kind;
            this.probe = probe;
        }

        private void readObject(ObjectInputStream in) throws Throwable {
            in.defaultReadObject();
            result = inContext("sync", task(kind, probe));
        }
    }

    static class Key implements Serializable {
        private final String kind;
        private final String probe;
        transient String result;

        Key(String kind, String probe) {
            this.kind = kind;
            this.probe = probe;
        }

        @Override
        public int hashCode() {
            try {
                result = inContext("sync", task(kind, probe));
            } catch (Throwable e) {
                result = e.toString();
            }
            return 1;
        }

        @Override
        public boolean equals(Object o) {
            return o == this;
        }
    }

    static class Finalized {
        private final String kind;
        private final String probe;

        Finalized(String kind, String probe) {
            this.kind = kind;
            this.probe = probe;
        }

        @Override
        protected void finalize() throws Throwable {
            finalized = inContext("sync", task(kind, probe));
        }
    }
}
