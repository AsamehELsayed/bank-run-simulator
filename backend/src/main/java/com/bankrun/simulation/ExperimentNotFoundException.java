package com.bankrun.simulation;

public class ExperimentNotFoundException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public ExperimentNotFoundException(long id) {
        super("No experiment with id " + id);
    }
}
