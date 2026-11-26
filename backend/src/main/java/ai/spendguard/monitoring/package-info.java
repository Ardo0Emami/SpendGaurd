/** monitoring module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "monitoring", allowedDependencies = {"assessment", "review", "modelregistry", "shared"})
package ai.spendguard.monitoring;

import org.springframework.modulith.ApplicationModule;
