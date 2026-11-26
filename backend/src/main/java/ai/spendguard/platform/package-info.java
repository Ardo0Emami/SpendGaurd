/** platform module (03 section 2.1). Public API lives in this package; internals in subpackages. */
@ApplicationModule(displayName = "platform", allowedDependencies = {"audit", "shared"})
package ai.spendguard.platform;

import org.springframework.modulith.ApplicationModule;
