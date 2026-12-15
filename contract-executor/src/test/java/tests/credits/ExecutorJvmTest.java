package tests.credits;

import com.credits.ExecutorApp;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.startsWith;
import static org.hamcrest.Matchers.containsInAnyOrder;

/**
 * The tests run on the class path with the default JVM options of JDK 11: the executor would refuse to serve there.
 */
public class ExecutorJvmTest {

    @Test
    void refusesTheClassPathAndTheDefaultOptions() {
        assertThat(ExecutorApp.unconfinedJvm(), containsInAnyOrder(
                "the executor runs outside its module",
                "the JDK's packages are open to the class path (--illegal-access=deny is missing)",
                "the module jdk.unsupported is present (--limit-modules without it is missing)"));
    }

    @Test
    void probesTheSandboxWithContractCode() {
        // the sandbox refuses the property read; the reflection into java.lang and into the executor only the JVM
        // options and the executor's module refuse; under the default options java.base is open to contracts
        final List<String> missing = ExecutorApp.unconfinedSandbox();
        assertThat(missing.size(), is(1));
        assertThat(missing.get(0), startsWith("contract code is not refused: property read: refused, reflection into java.lang: allowed, "
                                              + "reflection into the executor: allowed, "));
        assertThat(missing.get(0), containsString("open to contracts: java.base/java.lang,"));
    }
}
