package com.credits.thrift.utils;

import com.credits.exception.IncompatibleVersionException;
import com.credits.general.classload.ByteCodeContractClassLoader;
import com.credits.general.pojo.ByteCodeObjectData;
import exception.ContractExecutorException;

import java.util.ArrayList;
import java.util.List;
import static com.credits.ApplicationProperties.API_VERSION;
import com.credits.secure.PermissionsManager;
import com.credits.secure.Sandbox;

public class ContractExecutorUtils {

    // every class of a contract runs with the contract's permissions from the moment it is defined
    private static final PermissionsManager CONTRACT_PERMISSIONS = new PermissionsManager();

    // only a class the contract loader defined itself: loadClass returns an already loaded class when
    // the name is taken (the executor's own or the JDK's), and confining that would confine it
    // process-wide for every later call
    private static Class<?> confined(Class<?> loaded, ByteCodeContractClassLoader classLoader) {
        // (a contract's own call, today refused before it gets here, loads classes from contract code: they are
        // confined by their loader, and the sandbox takes no changes from contract code)
        if (loaded.getClassLoader() == classLoader && Sandbox.executorActs()) {
            CONTRACT_PERMISSIONS.dropSmartContractRights(loaded);
        }
        return loaded;
    }

    public static Class<?> findRootClass(List<Class<?>> classes) {
        return classes.stream()
                .filter(clazz -> !clazz.getName().contains("$"))
                // the first, in the order of the deploy's byte code (findAny gives the same on this sequential stream)
                .findFirst()
                .orElseThrow(() -> new ContractExecutorException("executor class not compiled"));
    }

    public static void loadClassesToClassloader(List<ByteCodeObjectData> objectDataList, ByteCodeContractClassLoader classLoader) {
        final List<Class<?>> classes = new ArrayList<>(objectDataList.size());
        objectDataList.forEach(o -> classes.add(confined(classLoader.loadClass(o.getName(), o.getByteCode()), classLoader)));
        Sandbox.setRootClassIfAbsent(classLoader, classes);
    }

    public static List<Class<?>> compileSmartContractByteCode(List<ByteCodeObjectData> smartContractByteCodeData,
                                                              ByteCodeContractClassLoader byteCodeContractClassLoader) {
        
        List<Class<?>> compiledClasses = new ArrayList<>(smartContractByteCodeData.size());
        for (ByteCodeObjectData compilationUnit : smartContractByteCodeData) {
            compiledClasses.add(confined(byteCodeContractClassLoader.loadClass(compilationUnit.getName(), compilationUnit.getByteCode()),
                                          byteCodeContractClassLoader));
        }
        Sandbox.setRootClassIfAbsent(byteCodeContractClassLoader, compiledClasses);
        return compiledClasses;
    }

    public static void validateVersion(short version) {
        if (version != API_VERSION) {
            throw new IncompatibleVersionException(String.format("Invalid version %s, %s expected", version, API_VERSION));
        }
    }
}
