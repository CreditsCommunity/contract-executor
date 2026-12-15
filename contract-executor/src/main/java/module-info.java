// The executor's own code: a named module that opens nothing, so that no other code (contract code above all) can
// reach into it by reflection, and exports only com.credits.scapi.support, what the contract API's classes call.
// The libraries, the contract API and the contracts stay on the class path, which this module reads
// (--add-reads com.credits.contract.executor=ALL-UNNAMED, at compile and run time).
module com.credits.contract.executor {
    requires java.management;
    exports com.credits.scapi.support;
}
