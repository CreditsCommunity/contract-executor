package service.executor;

// the executor's ExecutorServices, looked up by name: the executor depends on this library, not the other way round
final class ExecutorServicesHolder {

    static final ExecutorServices INSTANCE = load();

    private ExecutorServicesHolder() {
    }

    private static ExecutorServices load() {
        try {
            return (ExecutorServices) Class.forName("com.credits.scapi.support.ContractServices").getMethod("instance").invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("the executor's services are not available", e);
        }
    }
}
