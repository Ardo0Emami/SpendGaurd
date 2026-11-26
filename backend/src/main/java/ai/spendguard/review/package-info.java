/** review module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "review", allowedDependencies = {"expense", "assessment", "audit", "shared"})
package ai.spendguard.review;

import org.springframework.modulith.ApplicationModule;
