package com.bankrun.ledger.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.SQLException;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.http.MockHttpInputMessage;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.ServletWebRequest;
import org.springframework.web.server.ResponseStatusException;

/** Direct unit tests of the problem mapping that is hard to provoke over HTTP. */
class LedgerProblemHandlerTests {

	private final LedgerProblemHandler handler = new LedgerProblemHandler();

	private static void assertLedgerBusy(ResponseEntity<ProblemDetail> response) {
		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(response.getHeaders().getFirst("Retry-After")).isEqualTo("1");
		assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
		assertThat(response.getBody().getType().toString()).isEqualTo("urn:bankrun:problem:ledger-busy");
	}

	@Test
	void queryTimeoutMapsToLedgerBusy() {
		assertLedgerBusy(handler.ledgerBusy(new QueryTimeoutException("timeout")));
	}

	@Test
	void connectionAcquisitionFailureMapsToLedgerBusy() {
		assertLedgerBusy(handler.ledgerBusy(new CannotGetJdbcConnectionException("pool exhausted",
				new SQLException("no connection"))));
	}

	/** M5 load test: a full pool surfaces from the transaction manager, which must not become a 500. */
	@Test
	void exhaustedPoolAtTransactionStartResolvesToLedgerBusy() {
		var resolver = new org.springframework.web.method.annotation.ExceptionHandlerMethodResolver(
				LedgerProblemHandler.class);

		assertThat(resolver.resolveMethod(new org.springframework.transaction.CannotCreateTransactionException(
				"Could not open JDBC Connection for transaction")).getName()).isEqualTo("ledgerBusy");
	}

	@Test
	void resourceFailureMapsToLedgerBusy() {
		assertLedgerBusy(handler.ledgerBusy(new DataAccessResourceFailureException("db down")));
	}

	@Test
	void unexpectedExceptionMapsToGeneric500WithoutInternals() {
		ResponseEntity<ProblemDetail> response = handler.unexpected(
				new IllegalStateException("select * from secret_table failed"));

		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
		assertThat(response.getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_PROBLEM_JSON);
		ProblemDetail body = response.getBody();
		assertThat(body.getType() == null ? "about:blank" : body.getType().toString()).isEqualTo("about:blank");
		assertThat(body.getStatus()).isEqualTo(500);
		assertThat(body.getDetail()).doesNotContain("secret_table").doesNotContain("IllegalStateException");
	}

	@Test
	void springMvcExceptionsAreStillMappedByTheInheritedHandlers() throws Exception {
		ServletWebRequest request = new ServletWebRequest(new MockHttpServletRequest());

		ResponseEntity<Object> unreadable = handler.handleException(
				new HttpMessageNotReadableException("bad json", new MockHttpInputMessage(new byte[0])), request);
		ResponseEntity<Object> notFound = handler.handleException(
				new ResponseStatusException(HttpStatus.NOT_FOUND), request);

		assertThat(unreadable.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
		assertThat(unreadable.getBody()).isInstanceOf(ProblemDetail.class);
		assertThat(notFound.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
	}
}
