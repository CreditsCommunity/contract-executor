package com.credits.scapi.support;

import com.credits.general.classload.ByteCodeContractClassLoader;
import com.credits.general.pojo.ByteCodeObjectData;
import com.credits.general.pojo.MethodDescriptionData;
import com.credits.general.thrift.generated.Variant;
import com.credits.general.util.compiler.CompilationException;
import com.credits.secure.Sandbox;
import exception.ContractExecutorException;
import pojo.ReturnValue;
import pojo.SmartContractConstants;
import pojo.apiexec.GetSmartCodeResultData;
import pojo.apiexec.SmartContractGetResultData;
import pojo.session.DeployContractSession;
import pojo.session.InvokeMethodSession;
import service.executor.ContractExecutorService;
import service.executor.ExecutorServices;
import service.executor.SmartContractContext;
import service.node.NodeApiExecInteractionService;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * What the contract API's classes (sc-api-support, on the class path) get from the executor: the services their
 * methods call and the constants of a contract's constructor. The only package of the executor's module others can
 * link to; what it holds stays in the module, which opens nothing.
 */
public final class ContractServices implements ExecutorServices {

    private static final ContractServices INSTANCE = new ContractServices();
    private static final NodeApi NODE_API = new NodeApi();
    private static final Executor EXECUTOR = new Executor();
    // thread id -> the constants of the contract constructed on that thread
    private static final Map<Long, SmartContractConstants> CONSTANTS = new ConcurrentHashMap<>();

    private static volatile NodeApiExecInteractionService nodeApi;
    private static volatile ContractExecutorService executor;

    private ContractServices() {
    }

    public static ExecutorServices instance() {
        return INSTANCE;
    }

    /** The services the contract API's classes call from now on; the executor's own call only. */
    public static void publish(NodeApiExecInteractionService nodeApiService, ContractExecutorService executorService) {
        Sandbox.requireExecutorActs();
        nodeApi = nodeApiService;
        executor = executorService;
    }

    @Override
    public NodeApiExecInteractionService nodeApiService() {
        return NODE_API;
    }

    @Override
    public ContractExecutorService contractExecutorService() {
        return EXECUTOR;
    }

    @Override
    public void putConstants(long threadId, SmartContractConstants constants) {
        Sandbox.requireExecutorActs();
        CONSTANTS.put(threadId, constants);
    }

    @Override
    public void removeConstants(long threadId) {
        Sandbox.requireExecutorActs();
        CONSTANTS.remove(threadId);
    }

    // the constants of the current thread only
    @Override
    public SmartContractConstants takeConstants(long threadId) {
        return threadId == Thread.currentThread().getId() ? CONSTANTS.remove(threadId) : null;
    }

    // the node's API as contracts use it: nothing else of the executor's service
    private static final class NodeApi implements NodeApiExecInteractionService {
        @Override
        public byte[] getSeed(long accessId) {
            return nodeApi.getSeed(accessId);
        }

        @Override
        public GetSmartCodeResultData getSmartCode(long accessId, String addressBase58) {
            return nodeApi.getSmartCode(accessId, addressBase58);
        }

        @Override
        @Deprecated
        public void sendTransaction(long accessId, String source, String target, double amount, double fee, byte[] userData) {
            nodeApi.sendTransaction(accessId, source, target, amount, fee, userData);
        }

        @Override
        public void sendTransaction(long accessId, String source, String target, double amount, byte[] userData) {
            nodeApi.sendTransaction(accessId, source, target, amount, userData);
        }

        @Override
        public int getWalletId(long accessId, String addressBase58) {
            return nodeApi.getWalletId(accessId, addressBase58);
        }

        @Override
        public SmartContractGetResultData getExternalSmartContractByteCode(long accessId, String addressBase58) {
            return nodeApi.getExternalSmartContractByteCode(accessId, addressBase58);
        }

        @Override
        public BigDecimal getBalance(String addressBase58) {
            return nodeApi.getBalance(addressBase58);
        }

        @Override
        public long getBlockchainTimeMills(long accessId) {
            return nodeApi.getBlockchainTimeMills(accessId);
        }
    }

    private static final class Executor implements ContractExecutorService {
        @Override
        public ReturnValue deploySmartContract(DeployContractSession session) throws ContractExecutorException {
            return executor.deploySmartContract(session);
        }

        @Override
        public ReturnValue executeSmartContract(InvokeMethodSession session) throws ContractExecutorException {
            return executor.executeSmartContract(session);
        }

        @Override
        public List<MethodDescriptionData> getContractMethods(List<ByteCodeObjectData> byteCodeObjectDataList) throws ContractExecutorException {
            return executor.getContractMethods(byteCodeObjectDataList);
        }

        @Override
        public List<MethodDescriptionData> getContractMethods(Class<?> contractClass) throws ContractExecutorException {
            return executor.getContractMethods(contractClass);
        }

        @Override
        public List<ByteCodeObjectData> compileContractClass(String sourceCode) throws ContractExecutorException, CompilationException {
            return executor.compileContractClass(sourceCode);
        }

        @Override
        public List<Class<?>> buildContractClass(List<ByteCodeObjectData> byteCodeObjectDataList) {
            return executor.buildContractClass(byteCodeObjectDataList);
        }

        @Override
        public Map<String, Variant> getContractVariables(List<ByteCodeObjectData> contractBytecode, byte[] contractState)
        throws ContractExecutorException {
            return executor.getContractVariables(contractBytecode, contractState);
        }

        @Override
        public Object executeExternalSmartContact(SmartContractContext contractContext, String invokingContractAddress, String method,
                                                  Object[] params) {
            return executor.executeExternalSmartContact(contractContext, invokingContractAddress, method, params);
        }

        @Override
        public ByteCodeContractClassLoader getSmartContractClassLoader() {
            return executor.getSmartContractClassLoader();
        }
    }
}
