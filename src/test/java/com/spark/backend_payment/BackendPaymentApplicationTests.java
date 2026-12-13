package com.spark.backend_payment;

import static org.assertj.core.api.Assertions.assertThat;

import com.spark.backend_payment.application.port.in.CreatePaymentUseCase;
import com.spark.backend_payment.application.service.CreatePaymentService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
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

	@Autowired
	private ApplicationContext applicationContext;

	@Autowired
	private CreatePaymentService createPaymentService;

	@Autowired
	private CreatePaymentUseCase createPaymentUseCase;

	@Test
	void contextLoads() {}

	@Test
	@DisplayName("CreatePaymentService 빈이 Spring 생성자 주입으로 등록된다")
	void loadsCreatePaymentServiceBean() {
		assertThat(createPaymentService).isNotNull();
		assertThat(createPaymentUseCase).isSameAs(createPaymentService);
		assertThat(applicationContext.getBean(CreatePaymentService.class))
				.isSameAs(createPaymentService);
	}
}
