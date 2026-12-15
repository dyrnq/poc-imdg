package com.poc.imdg.api;

/** Thrown by a probe when the capability exists only in the commercial edition. */
public class EnterpriseFeatureException extends UnsupportedOperationException {

    private static final long serialVersionUID = 1L;

    public EnterpriseFeatureException(String message) {
        super(message);
    }
}
