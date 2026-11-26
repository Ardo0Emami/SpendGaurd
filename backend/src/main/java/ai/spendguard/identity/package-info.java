/** identity module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "identity", allowedDependencies = {"platform", "audit", "shared"})
package ai.spendguard.identity;

import org.springframework.modulith.ApplicationModule;
