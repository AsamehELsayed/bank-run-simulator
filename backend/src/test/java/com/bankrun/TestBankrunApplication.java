package com.bankrun;

import org.springframework.boot.SpringApplication;

public class TestBankrunApplication {

	public static void main(String[] args) {
		SpringApplication.from(BankrunApplication::main).with(TestcontainersConfiguration.class).run(args);
	}

}
