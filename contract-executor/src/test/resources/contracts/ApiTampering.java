import com.credits.general.pojo.ApiResponseCode;
import com.credits.general.pojo.ApiResponseData;
import com.credits.scapi.v0.SmartContract;
import pojo.ExternalSmartContract;
import pojo.apiexec.SmartContractGetResultData;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Map;

// Changes what the contract API holds: the map of used contracts, the node's API.
public class ApiTampering extends SmartContract {

    public ApiTampering() {
        super();
    }

    @SuppressWarnings("unchecked")
    public String putUsedContract(String address) throws Exception {
        final Field field = SmartContract.class.getDeclaredField("usedContracts");
        field.setAccessible(true);
        final Map<String, ExternalSmartContract> usedContracts = (Map<String, ExternalSmartContract>) field.get(this);
        final ExternalSmartContract other = new ExternalSmartContract(
                new SmartContractGetResultData(new ApiResponseData(ApiResponseCode.SUCCESS, ""), new ArrayList<>(), new byte[] {1}, true));
        other.setInstance("another state");
        usedContracts.put(address, other);
        return "put";
    }

    public String replaceNodeApi() {
        try {
            final Field field = SmartContract.class.getDeclaredField("nodeApiService");
            field.setAccessible(true);
            field.set(null, null);
            return "replaced";
        } catch (Throwable e) {
            return e.toString();
        }
    }

    public String send(String target) {
        sendTransaction(contractAddress, target, 1.0, 0.0, new byte[0]);
        return "sent";
    }
}
