package com.poc.imdg.api;

/**
 * One capability check. Probes that only need the vendor-neutral API are written once in
 * the tools module; probes that need product-specific calls live in the provider modules
 * and are contributed through {@link ImdgProvider#extraProbes()}.
 */
public interface FeatureProbe {

    /** Stable identifier, e.g. {@code "lock-mutex"}. */
    String id();

    /** One-line description shown in the matrix. */
    String description();

    /**
     * Runs the check.
     *
     * @return short evidence that the capability works, e.g. {@code "8000/8000 increments"}
     * @throws EnterpriseFeatureException    when the capability is commercial-only
     * @throws UnsupportedOperationException when the product cannot do this in the current mode
     * @throws Exception                     when the capability should work but the check failed
     */
    String run(ProbeContext context) throws Exception;

    @FunctionalInterface
    interface Body {
        String run(ProbeContext context) throws Exception;
    }

    static FeatureProbe of(String id, String description, Body body) {
        return new FeatureProbe() {
            @Override
            public String id() {
                return id;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public String run(ProbeContext context) throws Exception {
                return body.run(context);
            }
        };
    }
}
