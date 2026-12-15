package com.credits.secure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.security.*;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ForkJoinWorkerThread;

import static java.util.concurrent.TimeUnit.MILLISECONDS;

/**
 * This class establishes a security manager that confines the permissions for code executed through specific classes,
 * which may be specified by class, class name and/or class loader.
 * <p>
 * To 'execute through a class' means that the execution stack includes the class. E.g., if a method of class {@code A}
 * invokes a method of class {@code B}, which then invokes a method of class {@code C}, and all three classes were
 * previously {@link #confine(Class, Permissions) confined}, then for all actions that are executed by class {@code C}
 * the <i>intersection</i> of the three {@link Permissions} apply.
 * <p>
 * Contract code is confined by class loader: a class defined by a loader other than the JDK's and the executor's
 * (a contract class, its nested and lambda classes, and a class from any loader a contract creates) runs with the
 * contract permissions wherever it is on the stack. Each contract call runs in a thread group of its own
 * ({@link Call}): a thread the contract code starts runs with the contract permissions for every action, cannot touch
 * threads or groups outside its call, and ends with the call. A denial names the root class of the call, the contract
 * class with no '$' in its name.
 * <p>
 * Once the permissions for a class, class name or class loader are confined, they cannot be changed; this prevents any
 * attempts (e.g. of the confined class itself) to release the confinement.
 * <p>
 * Code example:
 * <pre>
 *  Runnable unprivileged = new Runnable() {
 *      public void run() {
 *          System.getProperty("user.dir");
 *      }
 *  };
 *
 *  // Run without confinement.
 *  unprivileged.run(); // Works fine.
 *
 *  // Set the most strict permissions.
 *  Sandbox.confine(unprivileged.getClass(), new Permissions());
 *  unprivileged.run(); // Throws a SecurityException.
 *
 *  // Attempt to change the permissions.
 *  {
 *      Permissions permissions = new Permissions();
 *      permissions.add(new AllPermission());
 *      Sandbox.confine(unprivileged.getClass(), permissions); // Throws a SecurityException.
 *  }
 *  unprivileged.run();
 * </pre>
 */
public final class Sandbox {

    private Sandbox() {
    }

    private static final Logger logger = LoggerFactory.getLogger(Sandbox.class);

    // the name a denial gives when no contract class is known for the code denied: code outside every call whose
    // class comes from no contract loader, nor from a loader a contract class defines
    static final String UNKNOWN_ROOT = "contract";
    // how long the threads of a call get to end after an interrupt, and how long the executor keeps stopping them
    private static final long REAP_WAIT_MS = 20;
    private static final long REAP_LIMIT_MS = 2_000;
    private static final RuntimePermission MODIFY_THREAD = new RuntimePermission("modifyThread");
    private static final RuntimePermission MODIFY_THREAD_GROUP = new RuntimePermission("modifyThreadGroup");
    // what changing the rules of the security manager amounts to
    private static final RuntimePermission SET_SECURITY_MANAGER = new RuntimePermission("setSecurityManager");

    private static final Map<Class<?>, AccessControlContext> CHECKED_CLASSES = Collections.synchronizedMap(new WeakHashMap<>());
    // contract loader -> the root class of the contract it defined; by identity, so that a lookup never runs a
    // loader's own hashCode() or equals()
    private static final Map<Integer, List<RootClass>> ROOT_CLASSES = new HashMap<>();
    private static final Set<Call> CALLS = ConcurrentHashMap.newKeySet();
    // set while the security manager reads a class loader with Class.getClassLoader() or ClassLoader.getParent()
    // (both final, JDK code only): the "getClassLoader" check those make is let through, and only that one
    private static final ThreadLocal<Boolean> LOOKING_UP = new ThreadLocal<>();
    private static final RuntimePermission GET_CLASS_LOADER = new RuntimePermission("getClassLoader");

    private enum Origin { JDK, EXECUTOR, CONTRACT, ACCESSOR }

    private static final ClassLoader PLATFORM_LOADER = ClassLoader.getPlatformClassLoader();
    private static final Set<ClassLoader> EXECUTOR_LOADERS = executorLoaders();
    private static final Class<?> ACCESSOR_LOADER = accessorLoader();
    private static final AccessControlContext CONTRACT_CONTEXT =
            new AccessControlContext(new ProtectionDomain[] {new ProtectionDomain(null, new PermissionsManager().getSmartContractPermissions())});
    private static final ClassValue<Origin> ORIGIN = new ClassValue<>() {
        @Override
        protected Origin computeValue(Class<?> type) {
            final Boolean outer = LOOKING_UP.get();
            LOOKING_UP.set(Boolean.TRUE);
            try {
                return originOf(type.getClassLoader());
            } finally {
                LOOKING_UP.set(outer);
            }
        }
    };
    private static final Manager MANAGER = new Manager();

    static {
        // Install our custom security manager.
        //System.out.println("Installing our custom security manager");
        if (System.getSecurityManager() != null) {
            throw new ExceptionInInitializerError("There's already a security manager set");
        }
        // the classes the security manager uses, loaded before it checks: loading one while it checks would be checked
        for (Class<?> used : new Class<?>[] {Origin.class, Call.class, RootClass.class, Manager.class}) {
            ORIGIN.get(used);
        }
        Origin.values();
        rootClass(PLATFORM_LOADER);
        System.setSecurityManager(MANAGER);
    }

    private static final class Manager extends SecurityManager {

        @Override
        public void checkPermission(Permission perm) {
            //System.out.println("Check permission" + perm.toString());
            assert perm != null;
            final Class<?>[] stack = getClassContext();
            if (LOOKING_UP.get() != null && ownLoaderLookup(perm, stack)) {
                return;
            }
            final Thread current = Thread.currentThread();
            final Call call = callOf(current);
            boolean contractChecked = false;
            if (startedByContract(current, call)) {
                checkContract(perm, call, firstContractClass(stack));
                contractChecked = true;
            }
            for (Class<?> clasS : stack) {
                if (origin(clasS) == Origin.CONTRACT) {
                    if (!contractChecked) {
                        checkContract(perm, call, clasS);
                        contractChecked = true;
                    }
                } else {
                    // Check if an ACC was set for the class.
                    AccessControlContext acc = Sandbox.CHECKED_CLASSES.get(clasS);
                    if (acc != null) {
                        try {
                            acc.checkPermission(perm);
                        } catch (AccessControlException e) {
                            throw new AccessControlException(denial(clasS.getTypeName(), e.getMessage()));
                        }
                    }
                }
            }
        }

        @Override
        public void checkAccess(Thread t) {
            if (t != Thread.currentThread() && t.getThreadGroup() != null) {
                confineToCall(t.getThreadGroup(), MODIFY_THREAD);
            }
            super.checkAccess(t);
        }

        @Override
        public void checkAccess(ThreadGroup g) {
            confineToCall(g, MODIFY_THREAD_GROUP);
            super.checkAccess(g);
        }

        // threads started during a call belong to the group of the call
        @Override
        public ThreadGroup getThreadGroup() {
            final Call call = callOf(Thread.currentThread());
            return call != null ? call.group : super.getThreadGroup();
        }

        // contract code may touch the threads and groups of its own call only, and of a call that has not ended
        private void confineToCall(ThreadGroup target, Permission perm) {
            final Class<?>[] stack = getClassContext();
            final Thread current = Thread.currentThread();
            final Call call = callOf(current);
            if (!contractActs(stack, startedByContract(current, call))
                    || call != null && !call.ended && call.group.parentOf(target)) {
                return;
            }
            throw new AccessControlException(denial(rootName(call, firstContractClass(stack)), deniedMessage(perm)));
        }

        Class<?>[] stack() {
            return getClassContext();
        }
    }

    // the check of the security manager's own loader lookup: this manager, then only Class and ClassLoader (the
    // final getClassLoader()/getParent() and the check they make), then the sandbox itself. No other code runs there
    private static boolean ownLoaderLookup(Permission perm, Class<?>[] stack) {
        if (!GET_CLASS_LOADER.equals(perm) || stack.length < 3 || stack[0] != Manager.class) {
            return false;
        }
        int i = 1;
        while (i < stack.length && (stack[i] == Class.class || stack[i] == ClassLoader.class)) {
            i++;
        }
        return i > 1 && i < stack.length && (stack[i] == Sandbox.class || stack[i] == ORIGIN.getClass());
    }

    private static void checkContract(Permission perm, Call call, Class<?> clasS) {
        try {
            CONTRACT_CONTEXT.checkPermission(perm);
        } catch (AccessControlException e) {
            throw new AccessControlException(denial(rootName(call, clasS), e.getMessage()));
        }
    }

    // "class <name> access denied (...)": the text of a denial since build 1518; built without indy string
    // concatenation, which would be linked while the security manager checks
    private static String denial(String className, String message) {
        return new StringBuilder("class ").append(className).append(' ').append(message).toString();
    }

    // the message of the AccessControlException an AccessControlContext throws
    private static String deniedMessage(Permission perm) {
        return new StringBuilder("access denied ").append(perm).toString();
    }

    private static Origin origin(Class<?> clasS) {
        return ORIGIN.get(clasS);
    }

    private static Origin originOf(ClassLoader loader) {
        if (loader == null || loader == PLATFORM_LOADER) {
            return Origin.JDK;
        }
        if (EXECUTOR_LOADERS.contains(loader)) {
            return Origin.EXECUTOR;
        }
        // the classes the JDK defines to call a method or constructor by reflection: the code they call decides
        if (loader.getClass() == ACCESSOR_LOADER) {
            return Origin.ACCESSOR;
        }
        return Origin.CONTRACT;
    }

    // contract code acts when the code nearest to the action, past the JDK and the libraries, is a contract's;
    // with no such code on the stack, when the thread is one a contract started
    private static boolean contractActs(Class<?>[] stack, boolean startedByContract) {
        for (Class<?> clasS : stack) {
            if (clasS == Manager.class) {
                continue;
            }
            final Origin origin = origin(clasS);
            if (origin == Origin.CONTRACT) {
                return true;
            }
            if (origin == Origin.EXECUTOR && clasS.getName().startsWith("com.credits.")) {
                return false;
            }
        }
        return startedByContract;
    }

    private static Class<?> firstContractClass(Class<?>[] stack) {
        for (Class<?> clasS : stack) {
            if (origin(clasS) == Origin.CONTRACT) {
                return clasS;
            }
        }
        return null;
    }

    // the root class of the call; else the root class of the contract whose loader defined the class, through the
    // loader's parents and the class of the loader (a contract's own loader); else the class name up to its first '$'
    private static String rootName(Call call, Class<?> clasS) {
        if (call != null && call.root != null) {
            return call.root;
        }
        if (clasS == null) {
            return UNKNOWN_ROOT;
        }
        final Boolean outer = LOOKING_UP.get();
        LOOKING_UP.set(Boolean.TRUE);
        try {
            final String root = rootOfLoader(clasS.getClassLoader(), 0);
            if (root != null) {
                return root;
            }
        } finally {
            LOOKING_UP.set(outer);
        }
        final String name = clasS.getName();
        final int end = name.indexOf('$');
        final int hidden = name.indexOf('/');
        return name.substring(0, end >= 0 ? end : hidden >= 0 ? hidden : name.length());
    }

    private static String rootOfLoader(ClassLoader classLoader, int depth) {
        for (ClassLoader loader = classLoader; loader != null && depth < 8; loader = loader.getParent(), depth++) {
            final String root = rootClass(loader);
            if (root != null) {
                return root;
            }
            final String ofLoaderClass = rootOfLoader(loader.getClass().getClassLoader(), depth + 1);
            if (ofLoaderClass != null) {
                return ofLoaderClass;
            }
        }
        return null;
    }

    private static Call callOf(Thread thread) {
        final ThreadGroup group = thread.getThreadGroup();
        if (group != null) {
            for (Call call : CALLS) {
                if (call.group.parentOf(group)) {
                    return call;
                }
            }
        }
        return null;
    }

    // a thread contract code started: any thread of a call but the executor's own while the call runs, and the
    // workers of the shared pool
    private static boolean startedByContract(Thread thread, Call call) {
        if (call != null) {
            return call.ended || thread != call.thread;
        }
        // getPool() of the JDK's own worker class only: a subclass may override it
        return thread instanceof ForkJoinWorkerThread && origin(thread.getClass()) == Origin.JDK
               && ((ForkJoinWorkerThread) thread).getPool() == ForkJoinPool.commonPool();
    }

    /** Whether the security manager in place is this sandbox's. */
    public static boolean installed() {
        return System.getSecurityManager() == MANAGER;
    }

    /**
     * Whether the current thread is one contract code started: what such a thread does is never part of a result.
     */
    public static boolean startedByContract() {
        final Thread current = Thread.currentThread();
        return startedByContract(current, callOf(current));
    }

    // what only the executor itself may do, from a thread of its own with no contract code on the stack
    /**
     * Whether the executor itself acts: from a thread of its own, outside every call, with no contract code on the
     * stack.
     */
    public static boolean executorActs() {
        final Thread current = Thread.currentThread();
        return callOf(current) == null && !startedByContract(current, null) && firstContractClass(MANAGER.stack()) == null;
    }

    /**
     * The root class of the contract whose classes the {@code loader} defined: the denials of its calls name it.
     */
    // what only the executor may do: anyone else gets the denial of the given permission, naming the root class
    private static void requireExecutor(Permission perm) {
        if (!executorActs()) {
            throw new AccessControlException(denial(rootName(callOf(Thread.currentThread()), firstContractClass(MANAGER.stack())),
                                                    deniedMessage(perm)));
        }
    }

    /** Refuses, with the usual denial, unless the executor itself acts (see {@link #executorActs()}). */
    public static void requireExecutorActs() {
        requireExecutor(SET_SECURITY_MANAGER);
    }

    public static void setRootClass(ClassLoader loader, Class<?> root) {
        if (executorActs()) {
            putRootClass(loader, root.getTypeName(), true);
        }
    }

    /**
     * Sets the root class of the contract whose classes the {@code loader} defined, unless one is set: the first of
     * the {@code classes} with no '$' in its name.
     */
    public static void setRootClassIfAbsent(ClassLoader loader, Iterable<Class<?>> classes) {
        if (executorActs()) {
            for (Class<?> clasS : classes) {
                if (!clasS.getName().contains("$")) {
                    putRootClass(loader, clasS.getTypeName(), false);
                    return;
                }
            }
        }
    }

    private static final class RootClass extends WeakReference<ClassLoader> {
        final String name;

        RootClass(ClassLoader loader, String name) {
            super(loader);
            this.name = name;
        }
    }

    private static void putRootClass(ClassLoader loader, String name, boolean replace) {
        synchronized (ROOT_CLASSES) {
            ROOT_CLASSES.values().forEach(entries -> entries.removeIf(entry -> entry.get() == null));
            ROOT_CLASSES.values().removeIf(List::isEmpty);
            final List<RootClass> entries = ROOT_CLASSES.computeIfAbsent(System.identityHashCode(loader), hash -> new ArrayList<>(1));
            for (Iterator<RootClass> i = entries.iterator(); i.hasNext(); ) {
                if (i.next().get() == loader) {
                    if (!replace) {
                        return;
                    }
                    i.remove();
                }
            }
            entries.add(new RootClass(loader, name));
        }
    }

    // no lambda here: the security manager calls it
    private static String rootClass(ClassLoader loader) {
        synchronized (ROOT_CLASSES) {
            final List<RootClass> entries = ROOT_CLASSES.get(System.identityHashCode(loader));
            if (entries != null) {
                for (RootClass entry : entries) {
                    if (entry.get() == loader) {
                        return entry.name;
                    }
                }
            }
            return null;
        }
    }

    /**
     * One run of contract code: a thread group with the executor's thread that runs the code, and any thread the code
     * starts. When the run is over, {@link #end()} stops the threads still running.
     */
    public static final class Call {
        private final ThreadGroup group;
        private final String root;
        private final String contractAddress;
        private volatile Thread thread;
        private volatile boolean ended;

        private Call(ThreadGroup group, String root, String contractAddress) {
            this.group = group;
            this.root = root;
            this.contractAddress = contractAddress;
        }

        /**
         * A run of the contract whose classes the {@code contractLoader} defined. The group has the name of the
         * current thread's group, as the thread that ran contract code before had.
         */
        public static Call open(ClassLoader contractLoader, String contractAddress) {
            requireExecutor(MODIFY_THREAD_GROUP);
            if (!installed()) {
                // the security manager was replaced: no contract code runs any more
                logger.error("the security manager is not the sandbox's: contract code is refused");
                throw new IllegalStateException("the security manager is not the sandbox's");
            }
            final ThreadGroup parent = Thread.currentThread().getThreadGroup();
            final Call call = new Call(new ThreadGroup(parent, parent.getName()), rootClass(contractLoader), contractAddress);
            CALLS.add(call);
            return call;
        }

        /** The executor's thread of the run. */
        public Thread newThread(Runnable task) {
            return own(new Thread(group, task));
        }

        /** The executor's thread of the run. */
        public Thread newThread(Runnable task, String name) {
            return own(new Thread(group, task, name));
        }

        private Thread own(Thread newThread) {
            if (thread != null) {
                throw new IllegalStateException("the call has its thread");
            }
            thread = newThread;
            return newThread;
        }

        /**
         * Ends the run: interrupts, then stops, the threads of the group still running, until none is left, then
         * destroys the group.
         */
        @SuppressWarnings("deprecation")
        public void end() {
            if (ended) {
                return;
            }
            ended = true;
            final Thread own = thread;
            if (own != null) {
                join(own, System.nanoTime() + MILLISECONDS.toNanos(REAP_WAIT_MS));
            }
            boolean reaped = false;
            final long limit = System.nanoTime() + MILLISECONDS.toNanos(REAP_LIMIT_MS);
            for (Thread[] live = liveThreads(); live.length > 0; live = liveThreads()) {
                reaped = true;
                for (Thread t : live) {
                    // interrupt() of the JDK's thread classes only: a subclass may override it, stop() is final
                    if (origin(t.getClass()) == Origin.JDK) {
                        t.interrupt();
                    }
                }
                final long wait = System.nanoTime() + MILLISECONDS.toNanos(REAP_WAIT_MS);
                for (Thread t : live) {
                    join(t, wait);
                }
                for (Thread t : live) {
                    if (t.isAlive()) {
                        t.stop();
                    }
                }
                if (System.nanoTime() - limit > 0) {
                    break;
                }
            }
            if (reaped) {
                logger.warn("{}: threads were still running at the end of the call of {} and were stopped", contractAddress, root);
            }
            destroy();
            // the calls that kept threads before
            for (Call call : CALLS) {
                if (call.ended && call != this) {
                    for (Thread t : call.liveThreads()) {
                        t.stop();
                    }
                    call.destroy();
                }
            }
        }

        private void destroy() {
            if (liveThreads().length == 0) {
                try {
                    group.destroy();
                } catch (IllegalThreadStateException notEmpty) {
                    // a thread started meanwhile: the next call ending tries again
                }
            }
            if (group.isDestroyed()) {
                CALLS.remove(this);
            } else {
                logger.warn("{}: threads of the call of {} are still running", contractAddress, root);
            }
        }

        private Thread[] liveThreads() {
            if (group.isDestroyed()) {
                return new Thread[0];
            }
            // not activeCount(), which calls that of every subgroup, and a subgroup may override it
            Thread[] threads = new Thread[64];
            int count;
            while ((count = group.enumerate(threads, true)) == threads.length) {
                threads = new Thread[threads.length * 2];
            }
            return Arrays.copyOf(threads, count);
        }

        private static void join(Thread thread, long deadline) {
            final long left = MILLISECONDS.convert(deadline - System.nanoTime(), java.util.concurrent.TimeUnit.NANOSECONDS);
            if (left > 0) {
                try {
                    thread.join(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    /**
     * All future actions that are executed through the given {@code clasS} will be checked against the given {@code
     * accessControlContext}.
     *
     * @throws SecurityException Permissions are already confined for the {@code clasS}, or the caller is not the
     * executor itself
     */
    public static void confine(Class<?> clasS, AccessControlContext accessControlContext) {
        //System.out.println("Sandbox confine 1:" + clasS.getName());
        requireExecutor(SET_SECURITY_MANAGER);
        if (!Sandbox.CHECKED_CLASSES.containsKey(clasS)) {
            Sandbox.CHECKED_CLASSES.put(clasS, accessControlContext);
        }
    }

    /**
     * All future actions that are executed through the given {@code clasS} will be checked against the given {@code
     * protectionDomain}.
     *
     * @throws SecurityException Permissions are already confined for the {@code clasS}
     */
    public static void confine(Class<?> clasS, ProtectionDomain protectionDomain) {
        //System.out.println("Sandbox confine 2:" + clasS.getName());
        requireExecutor(SET_SECURITY_MANAGER);
        Sandbox.confine(clasS, new AccessControlContext(new ProtectionDomain[] {protectionDomain}));
    }

    /**
     * All future actions that are executed through the given {@code clasS} will be checked against the given {@code
     * permissions}.
     *
     * @throws SecurityException Permissions are already confined for the {@code clasS}
     */
    public static void confine(Class<?> clasS, Permissions permissions) {
        //System.out.println("Sandbox confine 3:" + clasS.getName());
        requireExecutor(SET_SECURITY_MANAGER);
        Sandbox.confine(clasS, new ProtectionDomain(clasS.getProtectionDomain().getCodeSource(), permissions));
    }

    // the executor's loader and the application loader, with their parents
    private static Set<ClassLoader> executorLoaders() {
        final Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
        for (ClassLoader loader = Sandbox.class.getClassLoader(); loader != null; loader = loader.getParent()) {
            loaders.add(loader);
        }
        for (ClassLoader loader = ClassLoader.getSystemClassLoader(); loader != null; loader = loader.getParent()) {
            loaders.add(loader);
        }
        loaders.remove(PLATFORM_LOADER);
        return Collections.unmodifiableSet(loaders);
    }

    private static Class<?> accessorLoader() {
        try {
            return Class.forName("jdk.internal.reflect.DelegatingClassLoader", false, null);
        } catch (ClassNotFoundException e) {
            throw new ExceptionInInitializerError(e);
        }
    }
}
