package tests.credits.service.executor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import pojo.ReturnValue;
import tests.credits.SmartContactTestData;
import tests.credits.service.ContractExecutorTestContext;

import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.FilePermission;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.SocketPermission;
import java.net.URI;
import java.security.Permission;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.PropertyPermission;
import java.util.stream.Stream;

import static com.credits.general.pojo.ApiResponseCode.SUCCESS;
import static java.util.stream.Collectors.joining;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static tests.credits.TestUtils.readSourceCode;

/**
 * Contract code is confined by class loader and per-call thread group: every kind of contract class, in every context
 * it can run in, runs with the contract permissions; a denial names the root class of the contract; the threads a
 * contract starts end with its call.
 */
public class ContractConfinementTest extends ContractExecutorTestContext {

    private static final String ROOT = "ConfinementProbe";
    private static final long EXECUTION_TIME_MS = 2_000;
    private static final long GRACE_MS = 3_000;

    private static SmartContactTestData probeContract;
    private static SmartContactTestData threadsContract;

    @BeforeEach
    protected void setUp() throws Exception {
        super.setUp();
        // the executor initialises networking before any contract runs (its Thrift server); a contract cannot
        java.net.InetAddress.getLoopbackAddress();
        if (probeContract == null) {
            final String helper = compile("ConfinementProbeHelper",
                    "public class ConfinementProbeHelper implements java.util.function.Function<String, Object> {\n"
                    + "    public Object apply(String probe) {\n"
                    + "        try {\n"
                    + "            switch (probe) {\n"
                    + "                case \"property\": return System.getProperty(\"user.home\");\n"
                    + "                case \"file\": return new java.io.File(\"/tmp/confinement-probe\").exists();\n"
                    + "                default: return java.net.InetAddress.getByName(\"localhost\");\n"
                    + "            }\n"
                    + "        } catch (java.io.IOException e) {\n"
                    + "            throw new RuntimeException(e);\n"
                    + "        }\n"
                    + "    }\n"
                    + "}\n");
            final String defined = compile("com.credits.scapi.v0.ConfinementProbeDefined",
                    "package com.credits.scapi.v0;\npublic class ConfinementProbeDefined {}\n");
            probeContract = SmartContactTestData.builder()
                    .setSourceCode(readSourceCode("contracts/ConfinementProbe.java").replace("/*HELPER*/", helper).replace("/*DEFINED*/", defined))
                    .build();
            threadsContract = SmartContactTestData.builder().setSourceCode(readSourceCode("contracts/ContractThreads.java")).build();
        }
    }

    static Stream<Object[]> cases() {
        final List<Object[]> cases = new ArrayList<>();
        for (String kind : List.of("root", "inner", "anonymous", "lambda", "methodReference", "ownLoader", "ownLoaderNoParent", "jdk",
                                   "lookupDefine")) {
            for (String context : List.of("sync", "thread", "readObject", "hashCode", "finalizer", "async", "pool")) {
                for (String probe : kind.equals("lookupDefine") ? List.of("define") : List.of("property", "file", "resolve")) {
                    cases.add(new Object[] {kind, context, probe});
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest(name = "{0} {1} {2}")
    @MethodSource("cases")
    void contractCodeIsConfined(String kind, String context, String probe) {
        final byte[] state = deploySmartContract(probeContract).newContractState;
        ReturnValue result = executeSmartContract(probeContract, state, EXECUTION_TIME_MS, "run", kind, context, probe);
        if (context.equals("readObject") || context.equals("hashCode")) {
            assertThat(outcome(result), is("0 armed"));
            // the probe runs while the state is deserialized for the next call
            result = executeSmartContract(probeContract, result.newContractState, EXECUTION_TIME_MS, "result");
        }
        if (context.equals("pool") || context.equals("async")) {
            // contract code cannot start a worker of the shared pool (the async methods use it when it has more
            // than one thread); if the task runs, on a thread of its own, it is denied like everywhere else
            assertThat(outcome(result), anyOf(
                    is("0 java.security.AccessControlException: class " + ROOT + " access denied " + permission(probe)),
                    is("0 java.security.AccessControlException: class " + ROOT + " access denied " + new RuntimePermission("modifyThreadGroup")),
                    startsWith("0 java.lang.NoClassDefFoundError: Could not initialize class java.util.concurrent.ForkJoinWorkerThread"),
                    is("0 queued")));
            return;
        }
        assertThat(outcome(result), is("0 java.security.AccessControlException: class " + ROOT + " access denied " + permission(probe)));
    }

    @Test
    void contractCodeStillDoesWhatItMay() {
        final SmartContactTestData contract = SmartContactTestData.builder().setSourceCode(
                "import com.credits.scapi.v0.SmartContract;\n"
                + "import com.google.gson.Gson;\n"
                + "import java.math.BigInteger;\n"
                + "import java.util.*;\n"
                + "import java.util.stream.*;\n"
                + "public class Plain extends SmartContract {\n"
                + "    public Plain() { super(); }\n"
                + "    public String work() throws Exception {\n"
                + "        List<Integer> numbers = IntStream.range(0, 50).boxed().collect(Collectors.toList());\n"
                + "        int sum = numbers.stream().map(n -> n * 2).reduce(0, Integer::sum);\n"
                + "        Map<String, Integer> counts = new TreeMap<>();\n"
                + "        for (int i = 0; i < 20; i++) counts.merge(\"k\" + (i % 3), 1, Integer::sum);\n"
                + "        String json = \"\";\n"
                + "        for (int i = 0; i < 20; i++) json = new Gson().toJson(counts);\n"
                + "        BigInteger power = BigInteger.valueOf(3).pow(100).mod(BigInteger.valueOf(1_000_003));\n"
                + "        int[] fromThread = new int[1];\n"
                + "        Thread thread = new Thread(() -> fromThread[0] = 42);\n"
                + "        thread.start();\n"
                + "        thread.join();\n"
                + "        String version = System.getProperty(\"java.version\").isEmpty() ? \"none\" : \"some\";\n"
                + "        sendTransaction(\"from\", \"to\", 1.5, 0.0, new byte[0]);\n"
                + "        return sum + \" \" + json + \" \" + power + \" \" + fromThread[0] + \" \" + version;\n"
                + "    }\n"
                + "}\n").build();
        final byte[] state = deploySmartContract(contract).newContractState;
        final var result = executeSmartContract(contract, state, EXECUTION_TIME_MS, "work").executeResults.get(0);
        assertThat(result.status.code, is(SUCCESS.code));
        assertThat(result.result.getV_string(), is("2450 {\"k0\":7,\"k1\":7,\"k2\":6} " + BigInteger3pow100mod() + " 42 some"));
        assertThat(result.emittedTransactions.size(), is(1));
        assertThat(result.emittedTransactions.get(0).getAmount(), is(1.5));
    }

    static Stream<String> threadMethods() {
        return Stream.of("sleeping", "spinning", "replicating", "sendingFromThread", "parentGroup", "overridingInterrupt");
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("threadMethods")
    void contractThreadsEndWithTheCall(String method) throws Exception {
        final byte[] state = deploySmartContract(threadsContract).newContractState;
        final long start = System.currentTimeMillis();
        final var result = executeSmartContract(threadsContract, state, EXECUTION_TIME_MS, method).executeResults.get(0);
        assertThat(result.status.code, is(SUCCESS.code));
        switch (method) {
            case "sendingFromThread":
                // only the call's own thread passes on what it sends
                assertThat(result.emittedTransactions.size(), is(1));
                assertThat(result.emittedTransactions.get(0).getTarget(), is("fromCall"));
                assertThat(emittedTransactionsKept(), is(0));
                break;
            case "parentGroup":
                assertThat(result.result.getV_string(), is("java.security.AccessControlException: class ContractThreads access denied "
                                                           + new RuntimePermission("modifyThreadGroup")));
                break;
            default:
                assertThat(result.result.getV_string(), is("started"));
        }
        while (!contractThreads().isEmpty() && System.currentTimeMillis() - start < EXECUTION_TIME_MS + GRACE_MS) {
            Thread.sleep(10);
        }
        assertThat(contractThreads(), is(empty()));
        if (method.equals("overridingInterrupt")) {
            // the executor never runs a contract's interrupt() while it stops the threads
            assertThat(getFirstReturnValue(executeSmartContract(threadsContract, state, EXECUTION_TIME_MS, "interruptOverride")).getV_string(),
                       is("not called"));
        }
    }

    @Test
    void contractCodeCannotChangeWhatTheContractApiHolds() throws Exception {
        final SmartContactTestData contract = SmartContactTestData.builder().setSourceCode(readSourceCode("contracts/ApiTampering.java")).build();
        final byte[] state = deploySmartContract(contract).newContractState;
        // the answer has the contract's own state only
        final ReturnValue put = executeSmartContract(contract, state, EXECUTION_TIME_MS, "putUsedContract", "5B3YXqDTcWQFGAqEJQJP3Bg1ZK8FFtHtgCiFLT5VAxpe");
        assertThat(outcome(put), is("0 put"));
        assertThat(put.externalSmartContracts.keySet(), contains(contract.getContractAddressBase58()));
        // the node's API cannot be replaced
        final ReturnValue replaced = executeSmartContract(contract, state, EXECUTION_TIME_MS, "replaceNodeApi");
        assertThat(outcome(replaced), startsWith("0 java.lang.IllegalAccessException: Can not set static final"));
        final var sent = executeSmartContract(contract, state, EXECUTION_TIME_MS, "send", "target").executeResults.get(0);
        assertThat(sent.emittedTransactions.size(), is(1));
        assertThat(sent.emittedTransactions.get(0).getTarget(), is("target"));
    }

    @Test
    void contractCodeCannotChangeTheSandbox() {
        final byte[] state = deploySmartContract(probeContract).newContractState;
        final ReturnValue result = executeSmartContract(probeContract, state, EXECUTION_TIME_MS, "confineJdkClass");
        assertThat(outcome(result), is("0 java.security.AccessControlException: class " + ROOT + " access denied "
                                       + new RuntimePermission("setSecurityManager")));
        // the next calls deserialize their state as before
        final byte[] other = deploySmartContract(threadsContract).newContractState;
        assertThat(outcome(executeSmartContract(threadsContract, other, EXECUTION_TIME_MS, "parentGroup")),
                   startsWith("0 java.security.AccessControlException: class ContractThreads access denied"));
        assertThat(outcome(executeSmartContract(probeContract, result.newContractState, EXECUTION_TIME_MS, "loaderHooks")), is("0 not called"));
    }

    @Test
    void contractLoaderMethodsDoNotRunInTheSecurityManager() {
        // a class of a loader the contract made, denied outside every call (in a finalizer): the security manager
        // finds the root class by the loader's identity, never through its hashCode() or equals()
        final byte[] state = deploySmartContract(probeContract).newContractState;
        for (String kind : List.of("ownLoader", "ownLoaderNoParent")) {
            final ReturnValue result = executeSmartContract(probeContract, state, EXECUTION_TIME_MS, "run", kind, "finalizer", "property");
            assertThat(outcome(result), is("0 java.security.AccessControlException: class " + ROOT + " access denied " + permission("property")));
        }
        assertThat(getFirstReturnValue(executeSmartContract(probeContract, state, EXECUTION_TIME_MS, "loaderHooks")).getV_string(),
                   is("not called"));
    }

    @Test
    void sameResultsWhateverRanBefore() {
        // the denials of a method reference name the same class whatever ran before
        final List<String> first = new ArrayList<>();
        final List<String> second = new ArrayList<>();
        for (List<String> results : List.of(first, second)) {
            for (String kind : List.of("methodReference", "lambda", "inner")) {
                final byte[] state = deploySmartContract(probeContract).newContractState;
                results.add(getFirstReturnValue(executeSmartContract(probeContract, state, EXECUTION_TIME_MS, "run", kind, "sync", "property"))
                                    .getV_string());
            }
        }
        assertThat(second, is(first));
        assertTrue(first.stream().allMatch(r -> r.contains("class " + ROOT + " access denied")), String.join("\n", first));
    }

    private static String BigInteger3pow100mod() {
        return java.math.BigInteger.valueOf(3).pow(100).mod(java.math.BigInteger.valueOf(1_000_003)).toString();
    }

    private static String outcome(ReturnValue result) {
        final var method = result.executeResults.get(0);
        return method.status.code + " " + (method.status.code == SUCCESS.code ? method.result.getV_string() : method.status.message);
    }

    private static Permission permission(String probe) {
        switch (probe) {
            case "define":
                return new RuntimePermission("defineClass");
            case "property":
                return new PropertyPermission("user.home", "read");
            case "file":
                return new FilePermission("/tmp/confinement-probe", "read");
            default:
                return new SocketPermission("localhost", "resolve");
        }
    }

    private static List<String> contractThreads() {
        final List<String> names = new ArrayList<>();
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (thread.isAlive() && thread.getName().startsWith("contract-thread")) {
                names.add(thread.getName());
            }
        }
        return names;
    }

    private int emittedTransactionsKept() throws Exception {
        Class<?> type = spyNodeApiExecService.getClass();
        while (type != null) {
            try {
                final Field field = type.getDeclaredField("emittedTransactionsByThreadId");
                field.setAccessible(true);
                return ((Map<?, ?>) field.get(spyNodeApiExecService)).size();
            } catch (NoSuchFieldException e) {
                type = type.getSuperclass();
            }
        }
        throw new NoSuchFieldException("emittedTransactionsByThreadId");
    }

    // the class file of the source, as the elements of a Java byte array
    private static String compile(String className, String source) {
        final ByteArrayOutputStream classFile = new ByteArrayOutputStream();
        final var compiler = ToolProvider.getSystemJavaCompiler();
        final var files = new javax.tools.ForwardingJavaFileManager<>(compiler.getStandardFileManager(null, null, null)) {
            @Override
            public JavaFileObject getJavaFileForOutput(Location location, String name, JavaFileObject.Kind kind, javax.tools.FileObject sibling) {
                return new SimpleJavaFileObject(URI.create("bytes:///" + name + kind.extension), kind) {
                    @Override
                    public OutputStream openOutputStream() {
                        return classFile;
                    }
                };
            }
        };
        final var input = new SimpleJavaFileObject(URI.create("string:///" + className.replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        assertTrue(compiler.getTask(null, files, null, List.of("--release", "11"), null, List.of(input)).call());
        final byte[] bytes = classFile.toByteArray();
        final List<String> elements = new ArrayList<>();
        for (byte b : bytes) {
            elements.add(Byte.toString(b));
        }
        return elements.stream().collect(joining(","));
    }
}
