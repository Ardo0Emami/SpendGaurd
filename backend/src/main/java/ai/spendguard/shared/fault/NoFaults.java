package ai.spendguard.shared.fault;

import org.springframework.stereotype.Component;

/** Production binding: no fault is ever injected. */
@Component
public class NoFaults implements FaultInjector {

    @Override
    public void hit(String point) {
        // intentionally empty
    }
}
