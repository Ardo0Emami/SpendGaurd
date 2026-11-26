/** expense module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "expense", allowedDependencies = {"policy", "assessment", "audit", "shared"})
package ai.spendguard.expense;

import org.springframework.modulith.ApplicationModule;
