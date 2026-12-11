package com.bankrun.treasury;

import com.bankrun.TestcontainersConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest(properties = { "bankrun.ledger.reserve-strategy=SHARDED", "bankrun.ledger.reserve-shards=4" })
@Import(TestcontainersConfiguration.class)
class ShardedReserveTests extends ReserveStrategyContract {

	@Override
	int expectedShards() {
		return 3;
	}
}
