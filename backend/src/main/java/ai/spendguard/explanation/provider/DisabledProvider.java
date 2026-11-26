package ai.spendguard.explanation.provider;

/** Always unavailable (09 section 5.4): the deterministic evidence summary is shown instead. */
public class DisabledProvider implements ExplanationProvider {

    @Override
    public String id() { return "disabled"; }

    @Override
    public String configuredModel() { return null; }

    @Override
    public ProviderResult generate(ProviderRequest request) throws ProviderException {
        throw ProviderException.disabled();
    }
}
