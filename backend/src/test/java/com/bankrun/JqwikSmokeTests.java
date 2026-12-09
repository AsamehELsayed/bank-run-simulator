package com.bankrun;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

class JqwikSmokeTests {

	@Property
	boolean longAdditionIsCommutative(@ForAll long a, @ForAll long b) {
		return a + b == b + a;
	}

}
