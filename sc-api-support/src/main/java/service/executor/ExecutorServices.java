package service.executor;

import pojo.SmartContractConstants;
import service.node.NodeApiExecInteractionService;

/**
 * What the contract API's classes get from the executor, which provides it from its own module.
 */
public interface ExecutorServices {

    NodeApiExecInteractionService nodeApiService();

    ContractExecutorService contractExecutorService();

    void putConstants(long threadId, SmartContractConstants constants);

    void removeConstants(long threadId);

    SmartContractConstants takeConstants(long threadId);

    static ExecutorServices instance() {
        return ExecutorServicesHolder.INSTANCE;
    }
}
