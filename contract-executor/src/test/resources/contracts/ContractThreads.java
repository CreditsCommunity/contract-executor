import com.credits.scapi.v0.SmartContract;

// Starts threads that outlive the method: they end with the call.
public class ContractThreads extends SmartContract {

    public ContractThreads() {
        super();
    }

    public String sleeping() {
        start(() -> {
            try {
                Thread.sleep(3_600_000);
            } catch (InterruptedException ignored) {
            }
        });
        return "started";
    }

    public String spinning() {
        start(() -> {
            long i = 0;
            while (true) {
                i++;
            }
        });
        return "started";
    }

    static volatile String interruptOverride = "not called";

    // a thread class whose interrupt() tries a denied action and never returns
    public String overridingInterrupt() {
        new Thread("contract-thread") {
            @Override
            public void interrupt() {
                try {
                    interruptOverride = "allowed: " + (System.getProperty("user.home") != null);
                } catch (Throwable e) {
                    interruptOverride = e.toString();
                }
                while (true) {
                }
            }

            @Override
            public void run() {
                while (true) {
                }
            }
        }.start();
        return "started";
    }

    public String interruptOverride() {
        return interruptOverride;
    }

    public String replicating() {
        start(ContractThreads::replicate);
        return "started";
    }

    static void replicate() {
        try {
            start(ContractThreads::replicate);
            start(ContractThreads::replicate);
        } catch (Throwable ignored) {
        }
        long i = 0;
        while (true) {
            i++;
        }
    }

    public String sendingFromThread() throws Exception {
        final Thread thread = start(() -> sendTransaction("fromThread"));
        thread.join();
        sendTransaction("fromCall");
        start(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            sendTransaction("fromThreadAfterTheCall");
        });
        return "started";
    }

    private void sendTransaction(String target) {
        sendTransaction("from", target, 1.0, 0.0, new byte[0]);
    }

    public String parentGroup() throws Exception {
        final String[] outcome = new String[1];
        final Thread thread = start(() -> {
            try {
                outcome[0] = String.valueOf(Thread.currentThread().getThreadGroup().getParent());
            } catch (Throwable e) {
                outcome[0] = e.getClass().getName() + ": " + e.getMessage();
            }
        });
        thread.join();
        return outcome[0];
    }

    static Thread start(Runnable task) {
        final Thread thread = new Thread(task, "contract-thread");
        thread.start();
        return thread;
    }
}
