/** policy module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "policy", allowedDependencies = {"audit", "shared"})
package ai.spendguard.policy;

import org.springframework.modulith.ApplicationModule;
