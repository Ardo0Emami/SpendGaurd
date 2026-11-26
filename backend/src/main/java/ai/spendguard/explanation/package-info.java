/** explanation module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "explanation", allowedDependencies = {"assessment", "expense", "audit", "shared"})
package ai.spendguard.explanation;

import org.springframework.modulith.ApplicationModule;
