/** assessment module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "assessment", allowedDependencies = {"policy", "modelregistry", "audit", "shared"})
package ai.spendguard.assessment;

import org.springframework.modulith.ApplicationModule;
