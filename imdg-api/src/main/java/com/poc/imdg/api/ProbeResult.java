package com.poc.imdg.api;

/**
 * Outcome of a {@link FeatureProbe}.
 *
 * @param id     probe identifier
 * @param status outcome
 * @param detail short evidence, e.g. "5000/5000 increments" or the exception message
 * @param micros wall-clock time of the probe
 */
public record ProbeResult(String id, Status status, String detail, long micros) {

    public enum Status {
        /** The capability works in this mode. */
        OK,
        /** The product does not offer it in this mode (API missing or documented limitation). */
        UNSUPPORTED,
        /** The capability exists only in the commercial edition. */
        ENTERPRISE,
        /** The capability should work but the probe failed. */
        FAILED
    }
}
