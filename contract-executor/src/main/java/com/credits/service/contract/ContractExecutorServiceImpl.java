package com.credits.service.contract;

import com.credits.ApplicationProperties;
import com.credits.general.classload.ByteCodeContractClassLoader;
import com.credits.general.pojo.ApiResponseCode;
import com.credits.general.pojo.ApiResponseData;
import com.credits.general.pojo.ByteCodeObjectData;
import com.credits.general.pojo.MethodDescriptionData;
import com.credits.general.thrift.generated.Variant;
import com.credits.general.util.GeneralConverter;
import com.credits.general.util.compiler.CompilationException;
import com.credits.general.util.compiler.InMemoryCompiler;
import com.credits.secure.PermissionsManager;
import com.credits.scapi.support.ContractServices;
import com.credits.secure.Sandbox;
import com.credits.service.node.apiexec.NodeApiExecInteractionServiceImpl;
import exception.ContractExecutorException;
import pojo.ExternalSmartContract;
import pojo.ReturnValue;
import pojo.apiexec.SmartContractGetResultData;
import pojo.session.DeployContractSession;
import pojo.session.InvokeMethodSession;
import service.executor.ContractExecutorService;
import service.executor.SmartContractContext;
import service.node.NodeApiExecStoreTransactionService;

import javax.inject.Inject;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;


import static com.credits.general.serialize.Serializer.deserialize;
import static com.credits.general.serialize.Serializer.serialize;
import static com.credits.service.BackwardCompatibilityService.allVersionsSmartContractClass;
import static com.credits.service.contract.CurrentThreadMethodExecutor.createCurrentThreadMethodExecutor;
import static com.credits.thrift.utils.ContractExecutorUtils.*;
import static com.credits.utils.ContractExecutorServiceUtils.*;
import static java.util.Collections.singletonList;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.toList;


public class ContractExecutorServiceImpl implements ContractExecutorService {

    private final PermissionsManager permissionManager;
    private final NodeApiExecStoreTransactionService nodeApiExecService;
    private final ApplicationProperties properties;

    @Inject
    public ContractExecutorServiceImpl(NodeApiExecStoreTransactionService nodeApiExecService,
                                       PermissionsManager permissionManager,
                                       ExecutorService threadPoolExecutor,
                                       ApplicationProperties properties) {
        this.permissionManager = permissionManager;
        this.nodeApiExecService = nodeApiExecService;
        this.properties = properties;
        // what the contract API's classes call: published to them through the executor's module, not by writing
        // their fields; the classes are initialised here, at start, as before
        ContractServices.publish(nodeApiExecService, this);
        allVersionsSmartContractClass.forEach(ContractExecutorServiceImpl::initialise);
        permissionManager.grantAllPermissions(NodeApiExecInteractionServiceImpl.class);
    }

    @Override
    public ReturnValue deploySmartContract(DeployContractSession session) throws ContractExecutorException {
        final var contractClass = findRootClass(compileClassesAndDropPermissions(session.byteCodeObjectDataList, getSmartContractClassLoader()));
        dropRightsOfContractClass(contractClass);
        final var methodResult = new Deployer(session, contractClass).deploy();
        final var newContractState = methodResult.getInvokedObject() != null
                                     ? ContractCodeLimit.run("serialize", session.executionTime, contractClass.getClassLoader(),
                                                             session.contractAddress, () -> serialize(methodResult.getInvokedObject()))
                                     : new byte[0];
        return new ReturnValue(newContractState,
                               singletonList(methodResult.getException() == null
                                             ? createSuccessMethodResult(methodResult, nodeApiExecService)
                                             : createFailureMethodResult(methodResult, nodeApiExecService)),
                               session.usedContracts);
    }

    @Override
    public ReturnValue executeSmartContract(InvokeMethodSession session) throws ContractExecutorException {
        final var contractClassLoader = getSmartContractClassLoader();
        loadClassesToClassloader(session.byteCodeObjectDataList,contractClassLoader);
        final var instance = ContractCodeLimit.run("deserialize", session.executionTime, contractClassLoader, session.contractAddress,
                                                   () -> deserialize(session.contractState, contractClassLoader));

        addThisContractToUsedContracts(session, instance);
        // the contract gets a map of its own: what it puts there never becomes a state of the answer
        final Map<String, ExternalSmartContract> contractView = new HashMap<>(session.usedContracts);
        initNonStaticContractFields(session.accessId, session.initiatorAddress, contractView, instance);
        return executeContractMethod(session, instance, contractView);
    }

    private ReturnValue executeContractMethod(InvokeMethodSession session, Object contractInstance,
                                              Map<String, ExternalSmartContract> contractView) {
        final var executor = new LimitTimeThreadMethodExecutor(session, contractInstance);
        final var contractLoader = contractInstance.getClass().getClassLoader();
        dropRightsOfContractClass(contractInstance.getClass());
        final var methodResults = executor.executeIntoLimitTimeThread();

        // the answer has the contract's own state and those of the contracts it called through the executor, under
        // the addresses the executor recorded for them, with the instances it made: nothing contract code puts in
        // its map of used contracts
        final Map<String, ExternalSmartContract> answered = new HashMap<>();
        final Map<String, Object> instances = new HashMap<>();
        answered.put(session.contractAddress, session.usedContracts.get(session.contractAddress));
        instances.put(session.contractAddress, session.usedContracts.get(session.contractAddress).getInstance());
        for (MethodResult methodResult : methodResults) {
            methodResult.getCalledContracts().forEach((address, called) -> {
                // the live instances at the end, as the executor serialised its used contracts before (on 1518 no
                // call of another contract gets this far); none if the executor made no instance
                if (!address.equals(session.contractAddress) && called.instance != null) {
                    answered.put(address, called.entry);
                    instances.put(address, called.instance);
                }
            });
        }
        answered.forEach((address, contract) -> contract.getContractData().setContractState(
                ContractCodeLimit.run("serialize", session.executionTime, contractLoader, session.contractAddress,
                                      () -> serialize(instances.get(address)))));
        ReturnValue res = new ReturnValue(session.usedContracts.get(session.contractAddress).getContractData().getContractState(),
                               methodResults.stream()
                                       .map(mr -> mr.getException() == null
                                                  ? createSuccessMethodResult(mr, nodeApiExecService)
                                                  : createFailureMethodResult(mr, nodeApiExecService))
                                       .collect(toList()),
                               answered);
        return res;
    }

    @Override
    public List<MethodDescriptionData> getContractMethods(List<ByteCodeObjectData> byteCodeObjectDataList) {
        requireNonNull(byteCodeObjectDataList, "bytecode of executor class is null");

        final var contractClass = findRootClass(compileSmartContractByteCode(byteCodeObjectDataList, getSmartContractClassLoader()));
        return SmartContractAnalyzer.getContractMethods(contractClass);
    }

    @Override
    public List<MethodDescriptionData> getContractMethods(Class<?> contractClass) throws ContractExecutorException {
        requireNonNull(contractClass, "executor class is null");

        return SmartContractAnalyzer.getContractMethods(contractClass);
    }

    @Override
    public Map<String, Variant> getContractVariables(List<ByteCodeObjectData> byteCodeObjectDataList, byte[] contractState)
    throws ContractExecutorException {
        requireNonNull(byteCodeObjectDataList, "bytecode of contract class is null");
        requireNonNull(contractState, "contract state is null");
        if (contractState.length == 0) throw new ContractExecutorException("contract state is empty");

        var contractClassLoader = new ByteCodeContractClassLoader();
        compileSmartContractByteCode(byteCodeObjectDataList, contractClassLoader);
        return SmartContractAnalyzer.getContractVariables(
                ContractCodeLimit.run("deserialize", 0, contractClassLoader, null, () -> deserialize(contractState, contractClassLoader)));
    }

    @Override
    public List<ByteCodeObjectData> compileContractClass(String sourceCode) throws ContractExecutorException, CompilationException {
        requireNonNull(sourceCode, "sourceCode of executor class is null");
        if (sourceCode.isEmpty()) throw new ContractExecutorException("sourceCode of executor class is empty");
        
        final var compilationPackage = new InMemoryCompiler(properties.jdkPath).compileSourceCode(sourceCode);
        permissionManager.dropSmartContractRights(compilationPackage.getClass());
        List<ByteCodeObjectData> res = GeneralConverter.compilationPackageToByteCodeObjectsData(compilationPackage);
        return res;
    }

    @Override
    public List<Class<?>> buildContractClass(List<ByteCodeObjectData> byteCodeObjectDataList) {
        requireNonNull(byteCodeObjectDataList, "bytecode of executor class is null");

        return compileClassesAndDropPermissions(byteCodeObjectDataList, getSmartContractClassLoader());
    }

    @Override
    public Object executeExternalSmartContact(SmartContractContext contractContext, String invokingContractAddress, String method, Object[] params) {
        verifyPayableCall(method);
        return createCurrentThreadMethodExecutor(contractContext, invokingContractAddress, method, params).execute();
    }

    private static void initialise(Class<?> clazz) {
        try {
            Class.forName(clazz.getName(), true, clazz.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    private void verifyPayableCall(String method) {
        if (method.equals("payable")) throw new ContractExecutorException("payable method cannot be called");
    }

    private void addThisContractToUsedContracts(InvokeMethodSession session, Object instance) {
        ExternalSmartContract usedContract = new ExternalSmartContract(
                new SmartContractGetResultData(
                        new ApiResponseData(ApiResponseCode.SUCCESS, ""),
                        session.byteCodeObjectDataList,
                        session.contractState,
                        true));
        usedContract.setInstance(instance);
        session.usedContracts.put(session.contractAddress, usedContract);
    }

    // A contract's root class is always defined by a contract loader. One returned because its name is
    // taken (one of the executor's own classes or the JDK's) is refused: confining it would confine it
    // for the whole process, and running it unconfined would run it with the executor's permissions.
    private void dropRightsOfContractClass(Class<?> contractClass) {
        if (!(contractClass.getClassLoader() instanceof ByteCodeContractClassLoader)) {
            throw new ContractExecutorException("contract class " + contractClass.getName() + " is not defined by the contract");
        }
        permissionManager.dropSmartContractRights(contractClass);
        // the class a denial of this call names, as in build 1518, where it was the only class confined
        Sandbox.setRootClass(contractClass.getClassLoader(), contractClass);
    }

    private List<Class<?>> compileClassesAndDropPermissions(List<ByteCodeObjectData> byteCodeObjectList, ByteCodeContractClassLoader classLoader)
    throws ContractExecutorException {
        List<Class<?>> res = compileSmartContractByteCode(byteCodeObjectList, classLoader).stream()
                .collect(toList());
        return res;
    }


}
