package com.bankrun;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest
@Import(TestcontainersConfiguration.class)
class EventPublicationSchemaTests {

	@Autowired
	private JdbcTemplate jdbc;

	@Test
	void flywayAppliedV2Successfully() {
		Boolean success = jdbc.queryForObject(
				"SELECT success FROM flyway_schema_history WHERE version = '2'", Boolean.class);
		assertThat(success).isTrue();
	}

	@Test
	void eventPublicationTableExists() {
		String regclass = jdbc.queryForObject("SELECT to_regclass('event_publication')::text", String.class);
		assertThat(regclass).isNotNull();
	}

}
