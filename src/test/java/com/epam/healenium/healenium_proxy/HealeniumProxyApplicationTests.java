package com.epam.healenium.healenium_proxy;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "proxy.iam.internal-secret=test-internal-secret-0123456789abcdef")
class HealeniumProxyApplicationTests {

	@Test
	void contextLoads() {
	}

}
