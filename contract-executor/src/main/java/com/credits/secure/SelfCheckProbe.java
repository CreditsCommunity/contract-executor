package com.credits.secure;

import java.util.concurrent.Callable;

/**
 * Contract-like code the executor runs once at start, from a contract class loader of its own, to see that the sandbox
 * refuses it what it refuses contracts. Never loaded under this name by the executor itself: its class file is defined
 * in a loader that is then dropped. No string concatenation and no lambdas, whose first linking would otherwise
 * happen here, inside the sandbox.
 */
public class SelfCheckProbe implements Callable<String[]> {

    @Override
    public String[] call() {
        final String[] outcomes = new String[3];
        try {
            System.getProperty("user.home");
            outcomes[0] = "allowed";
        } catch (SecurityException e) {
            outcomes[0] = "refused";
        }
        try {
            Thread.class.getDeclaredField("group").setAccessible(true);
            outcomes[1] = "allowed";
        } catch (NoSuchFieldException e) {
            outcomes[1] = "no such field";
        } catch (RuntimeException e) {
            outcomes[1] = "refused";
        }
        try {
            Class.forName("com.credits.secure.Sandbox").getDeclaredField("CALLS").setAccessible(true);
            outcomes[2] = "allowed";
        } catch (NoSuchFieldException | ClassNotFoundException e) {
            outcomes[2] = "no such field";
        } catch (RuntimeException e) {
            outcomes[2] = "refused";
        }
        return outcomes;
    }
}
