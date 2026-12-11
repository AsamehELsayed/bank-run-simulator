package com.bankrun.simulation;

/** Customers cannot be generated for a FAILED bank. */
public class GenerationBankFailedException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	private final long bankId;

	public GenerationBankFailedException(long bankId) {
		super("Bank has failed, no customers can be added: " + bankId);
		this.bankId = bankId;
	}

	public long bankId() {
		return bankId;
	}
}
