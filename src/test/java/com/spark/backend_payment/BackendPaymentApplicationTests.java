package com.spark.backend_payment;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(
		properties = {
			// 컨텍스트 기동용 테스트 전용 값. 운영·공유 비밀키를 사용하지 않는다.
			"GATEWAY_INTERNAL_TOKEN_SECRET=cGF5bWVudC10ZXN0LWludGVybmFsLXRva2VuLXNlY3JldC0wMQ==",
			"stripe.secret-key=sk_test_dummy_context_only",
			"stripe.success-url=http://localhost:3000/payments/success",
			"stripe.cancel-url=http://localhost:3000/payments/cancel",
			"eureka.client.enabled=false",
			"spring.cloud.config.enabled=false",
			"spring.cloud.config.import-check.enabled=false"
		})
class BackendPaymentApplicationTests {

	@Test
	void contextLoads() {}
}
