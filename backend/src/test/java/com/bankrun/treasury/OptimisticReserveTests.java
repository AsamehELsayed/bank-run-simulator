package com.bankrun.treasury;

import com.bankrun.TestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = { "bankrun.ledger.reserve-strategy=OPTIMISTIC",
		"bankrun.ledger.reserve-max-retries=200" })
@Import(TestcontainersConfiguration.class)
class OptimisticReserveTests extends ReserveStrategyContract {
}
