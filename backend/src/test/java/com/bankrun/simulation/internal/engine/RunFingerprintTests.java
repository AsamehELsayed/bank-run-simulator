package com.bankrun.simulation.internal.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.bankrun.simulation.RunSnapshotTaken;
import org.junit.jupiter.api.Test;

class RunFingerprintTests {

	@Test
	void canonicalTextIsStable() {
		RunFingerprint fingerprint = new RunFingerprint("abc", 7L, 1, 3600L, 300);
		fingerprint.tick(0, 1, 1, 50L, 0, 0);
		fingerprint.snapshot(new RunSnapshotTaken(99L, 3600L, "OPERATING", "USD", 1, 2, 3, 4, 5, 6, 7, 8, 9, 10,
				11, null, true, 720, "0.000000", "1.000000", 12, 13, 14, false, true));
		fingerprint.customer(0, 50L);
		fingerprint.outcome("SURVIVED", null, null);

		assertThat(fingerprint.canonical()).isEqualTo("""
				V1|abc|7|1|3600|300
				T|0|1|1|50|0|0
				S|3600|OPERATING|1|2|3|4|5|6|7|8|9|10|11|-|720|0.000000|1.000000|false|true
				C|0|50
				O|SURVIVED|-|-""");
		assertThat(fingerprint.sha256()).hasSize(64);
	}
}
