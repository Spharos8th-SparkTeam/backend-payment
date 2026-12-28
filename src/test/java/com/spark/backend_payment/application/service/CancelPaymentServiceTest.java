package com.spark.backend_payment.application.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.spark.backend_payment.application.StripeCheckoutIdempotencyKeys;
import com.spark.backend_payment.application.port.in.CancelPaymentResult;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationInProgressException;
import com.spark.backend_payment.application.port.out.CheckoutSessionCreationRejectedException;
import com.spark.backend_payment.application.port.out.PaymentRepositoryPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CheckoutSessionResult;
import com.spark.backend_payment.application.port.out.StripeCheckoutPort.CreateCheckoutSessionCommand;
import com.spark.backend_payment.common.error.BusinessException;
import com.spark.backend_payment.common.error.ErrorCode;
import com.spark.backend_payment.config.StripeProperties;
import com.spark.backend_payment.domain.exception.ConcurrentPaymentUpdateException;
import com.spark.backend_payment.domain.model.CurrencyCode;
import com.spark.backend_payment.domain.model.Money;
import com.spark.backend_payment.domain.model.Payment;
import com.spark.backend_payment.domain.model.PaymentChangeSource;
import com.spark.backend_payment.domain.model.PaymentMethod;
import com.spark.backend_payment.domain.model.PaymentProvider;
import com.spark.backend_payment.domain.model.PaymentStatus;
import com.spark.backend_payment.domain.model.PaymentStatusChange;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

@ExtendWith(MockitoExtension.class)
class CancelPaymentServiceTest {

	private static final UUID PAYMENT_UUID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
	private static final UUID TRADE = UUID.fromString("22222222-2222-2222-2222-222222222222");
	private static final UUID BUYER = UUID.fromString("11111111-1111-1111-1111-111111111111");
	private static final UUID OTHER_BUYER = UUID.fromString("99999999-9999-9999-9999-999999999999");
	private static final UUID PRODUCT = UUID.fromString("33333333-3333-3333-3333-333333333333");
	private static final String SESSION_ID = "cs_test_1";
	private static final Instant TERMS_AGREED_AT = Instant.parse("2026-01-01T00:00:00Z");
	private static final Instant NOW = Instant.parse("2026-01-01T01:00:00Z");
	private static final Instant CANCELED_AT = Instant.parse("2026-01-01T01:00:00Z");
	private static final String ENVIRONMENT = "local";

	@Mock
	private PaymentRepositoryPort paymentRepositoryPort;

	@Mock
	private StripeCheckoutPort stripeCheckoutPort;

	@Mock
	private StripeProperties stripeProperties;

	@Mock
	private TransactionTemplate transactionTemplate;

	private CancelPaymentService service;

	@BeforeEach
	void setUp() {
		Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
		service = new CancelPaymentService(
				paymentRepositoryPort, stripeCheckoutPort, stripeProperties, transactionTemplate, clock);
		lenient()
				.doAnswer(invocation -> {
					Consumer<TransactionStatus> callback = invocation.getArgument(0);
					callback.accept(null);
					return null;
				})
				.when(transactionTemplate)
				.executeWithoutResult(any());
		lenient().when(stripeProperties.getEnvironment()).thenReturn(ENVIRONMENT);
	}

	@Test
	@DisplayName("Session 없는 READY에서 생성 진행 중이면 CHECKOUT_SESSION_UNAVAILABLE이고 DB를 유지한다")
	void rejectsReadyWithoutSessionWhenCreationInProgress() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationInProgressException("in progress"));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("복구 거절(요청 검증) 시 DB 상태를 유지한다")
	void keepsDbWhenRecoveryRejectedByValidation() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationRejectedException("parameter_invalid", "검증 거절"));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("복구 거절(인증) 시 DB 상태를 유지한다")
	void keepsDbWhenRecoveryRejectedByAuthentication() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationRejectedException(
						"AuthenticationException", "인증 실패"));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("복구 거절(권한) 시 DB 상태를 유지한다")
	void keepsDbWhenRecoveryRejectedByPermission() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new CheckoutSessionCreationRejectedException("PermissionException", "권한 없음"));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Stripe Session 생성 성공 후 DB 미저장이면 복구 Session ID를 저장하며 취소한다")
	void recoversOpenSessionCreatedButNotAttachedThenCancels() {
		Payment ready = readyWithoutSession();
		Payment canceledWithSession = canceledCopy(ready);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(ready), Optional.of(canceledWithSession));
		when(stripeCheckoutPort.createCheckoutSession(any())).thenReturn(openSession());
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(openSession()));
		when(stripeCheckoutPort.expireCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		ArgumentCaptor<CreateCheckoutSessionCommand> commandCaptor =
				ArgumentCaptor.forClass(CreateCheckoutSessionCommand.class);
		verify(stripeCheckoutPort).createCheckoutSession(commandCaptor.capture());
		assertThat(commandCaptor.getValue().stripeIdempotencyKey())
				.isEqualTo(StripeCheckoutIdempotencyKeys.forCheckoutSession(PAYMENT_UUID));
		assertThat(commandCaptor.getValue().environment()).isEqualTo(ENVIRONMENT);
		verify(stripeCheckoutPort).expireCheckoutSession(SESSION_ID);

		ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
		ArgumentCaptor<PaymentStatusChange> changeCaptor = ArgumentCaptor.forClass(PaymentStatusChange.class);
		verify(paymentRepositoryPort).update(paymentCaptor.capture(), changeCaptor.capture());
		assertThat(paymentCaptor.getValue().getProviderSessionId()).isEqualTo(SESSION_ID);
		assertThat(paymentCaptor.getValue().getStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(changeCaptor.getValue().previousStatus()).isEqualTo(PaymentStatus.READY);
		assertThat(changeCaptor.getValue().currentStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(changeCaptor.getValue().changeSource()).isEqualTo(PaymentChangeSource.USER);
	}

	@Test
	@DisplayName("복구된 Session이 expired면 Expire 없이 Session ID를 저장하며 CANCELED한다")
	void cancelsWhenRecoveredSessionAlreadyExpired() {
		Payment ready = readyWithoutSession();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(ready), Optional.of(canceledCopy(ready)));
		when(stripeCheckoutPort.createCheckoutSession(any())).thenReturn(expiredSession());
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
		verify(paymentRepositoryPort).update(paymentCaptor.capture(), any());
		assertThat(paymentCaptor.getValue().getProviderSessionId()).isEqualTo(SESSION_ID);
	}

	@Test
	@DisplayName("복구된 Session이 complete면 INVALID_PAYMENT_STATE로 거절한다")
	void rejectsWhenRecoveredSessionComplete() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));
		when(stripeCheckoutPort.createCheckoutSession(any())).thenReturn(completeSession());
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(completeSession()));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Session 미연결 복구 중 Stripe 네트워크 오류면 DB를 유지한다")
	void keepsDbWhenSessionRecoveryNetworkFails() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession()));
		when(stripeCheckoutPort.createCheckoutSession(any()))
				.thenThrow(new BusinessException(ErrorCode.BAD_GATEWAY));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Stripe 멱등 키 보존 기간이 지나면 Session을 재생성하지 않고 거절한다")
	void rejectsReadyWithoutSessionAfterIdempotencyRetention() {
		Instant staleAgreedAt = NOW.minus(CancelPaymentService.STRIPE_IDEMPOTENCY_RETENTION).minusSeconds(1);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(readyWithoutSession(staleAgreedAt)));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.CHECKOUT_SESSION_UNAVAILABLE);

		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("복구 취소 커밋 시 동일 Session이 이미 연결되어 있어도 CANCELED한다")
	void cancelsRecoveredSessionWhenPeerAlreadyAttachedSameSession() {
		Payment ready = readyWithoutSession();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(ready), Optional.of(canceledCopy(processingWithSession())));
		when(stripeCheckoutPort.createCheckoutSession(any())).thenReturn(expiredSession());
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		verify(paymentRepositoryPort).update(any(), any());
	}

	@Test
	@DisplayName("PROCESSING + open Session Expire 후 USER 출처로 CANCELED한다")
	void cancelsProcessingOpenSession() {
		Payment processing = processingWithSession();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processing), Optional.of(canceledCopy(processing)));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(openSession()));
		when(stripeCheckoutPort.expireCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.paymentUuid()).isEqualTo(PAYMENT_UUID);
		assertThat(result.status()).isEqualTo("CANCELED");
		assertThat(result.canceledAt()).isNotNull();

		ArgumentCaptor<Payment> paymentCaptor = ArgumentCaptor.forClass(Payment.class);
		ArgumentCaptor<PaymentStatusChange> changeCaptor = ArgumentCaptor.forClass(PaymentStatusChange.class);
		verify(paymentRepositoryPort).update(paymentCaptor.capture(), changeCaptor.capture());
		assertThat(paymentCaptor.getValue().getStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(changeCaptor.getValue().previousStatus()).isEqualTo(PaymentStatus.PROCESSING);
		assertThat(changeCaptor.getValue().currentStatus()).isEqualTo(PaymentStatus.CANCELED);
		assertThat(changeCaptor.getValue().changeSource()).isEqualTo(PaymentChangeSource.USER);
		assertThat(changeCaptor.getValue().reason()).isEqualTo(CancelPaymentService.USER_CANCEL_REASON);
		verify(stripeCheckoutPort, never()).createCheckoutSession(any());
	}

	@Test
	@DisplayName("이미 expired Session이면 Expire 없이 DB만 CANCELED한다")
	void cancelsWhenSessionAlreadyExpired() {
		Payment processing = processingWithSession();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processing), Optional.of(canceledCopy(processing)));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort).update(any(), any());
	}

	@Test
	@DisplayName("Expire 실패 후 재조회가 expired면 취소한다")
	void cancelsAfterExpireRejectedButSessionExpired() {
		Payment processing = processingWithSession();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processing), Optional.of(canceledCopy(processing)));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(openSession()), Optional.of(expiredSession()));
		when(stripeCheckoutPort.expireCheckoutSession(SESSION_ID)).thenReturn(Optional.empty());
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		verify(paymentRepositoryPort).update(any(), any());
	}

	@Test
	@DisplayName("complete Session은 INVALID_PAYMENT_STATE로 거절하고 DB를 바꾸지 않는다")
	void rejectsCompleteSession() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(completeSession()));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);

		verify(stripeCheckoutPort, never()).expireCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Expire 실패 후 재조회가 complete면 거절한다")
	void rejectsWhenExpireFailsAndSessionCompleted() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(openSession()), Optional.of(completeSession()));
		when(stripeCheckoutPort.expireCheckoutSession(SESSION_ID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Expire 결과가 불확실하면 BAD_GATEWAY이고 DB를 바꾸지 않는다")
	void rejectsUncertainExpireWithoutDbChange() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(openSession()), Optional.of(openSession()));
		when(stripeCheckoutPort.expireCheckoutSession(SESSION_ID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("Stripe 조회 실패(불확실) 시 DB를 CANCELED로 바꾸지 않는다")
	void rejectsRetrieveFailureWithoutDbChange() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenThrow(new BusinessException(ErrorCode.BAD_GATEWAY));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.BAD_GATEWAY);

		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("이미 CANCELED면 멱등 성공하고 기존 canceledAt을 유지한다")
	void idempotentCancelKeepsCanceledAt() {
		Payment canceled = canceledPayment();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.of(canceled));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		assertThat(result.canceledAt()).isEqualTo(CANCELED_AT);
		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("존재하지 않는 결제는 NOT_FOUND다")
	void missingPaymentReturnsNotFound() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID)).thenReturn(Optional.empty());

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.NOT_FOUND);
	}

	@Test
	@DisplayName("다른 회원 결제는 접근을 거부한다")
	void rejectsOtherBuyer() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, OTHER_BUYER))
				.isInstanceOf(com.spark.backend_payment.domain.exception.PaymentAccessDeniedException.class);

		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
	}

	@ParameterizedTest
	@EnumSource(value = PaymentStatus.class, names = {"SUCCEEDED", "REFUNDED"})
	@DisplayName("SUCCEEDED/REFUNDED는 결제 완료로 취소를 거절한다")
	void rejectsTerminalNonCanceledStatuses(PaymentStatus status) {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(paymentIn(status)));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);

		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("FAILED 취소는 결제 완료와 다른 오류로 거절한다")
	void rejectsFailedCancelAsNotCompleted() {
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(paymentIn(PaymentStatus.FAILED)));

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.PAYMENT_NOT_COMPLETED);

		verify(stripeCheckoutPort, never()).retrieveCheckoutSession(any());
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("CAS 충돌 후 이미 CANCELED면 이력 없이 멱등 성공한다")
	void concurrentCancelWithWebhookIsIdempotent() {
		Payment processing = processingWithSession();
		Payment canceledByWebhook = canceledCopy(processing);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processing), Optional.of(canceledByWebhook));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));
		doThrow(new ConcurrentPaymentUpdateException("cas"))
				.when(paymentRepositoryPort)
				.update(any(), any());

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		assertThat(result.canceledAt()).isEqualTo(canceledByWebhook.getCanceledAt());
	}

	@Test
	@DisplayName("CAS 충돌 후 SUCCEEDED면 INVALID_PAYMENT_STATE다")
	void concurrentCancelAfterApprovalIsRejected() {
		Payment processing = processingWithSession();
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processing), Optional.of(succeededPayment()));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(processingWithSession()));
		doThrow(new ConcurrentPaymentUpdateException("cas"))
				.when(paymentRepositoryPort)
				.update(any(), any());

		assertThatThrownBy(() -> service.cancelPayment(PAYMENT_UUID, BUYER))
				.isInstanceOf(BusinessException.class)
				.extracting(ex -> ((BusinessException) ex).getErrorCode())
				.isEqualTo(ErrorCode.INVALID_PAYMENT_STATE);
	}

	@Test
	@DisplayName("TX 진입 시 이미 CANCELED면 update를 호출하지 않는다")
	void skipsUpdateWhenAlreadyCanceledInTransaction() {
		Payment processing = processingWithSession();
		Payment canceled = canceledCopy(processing);
		when(paymentRepositoryPort.findByPaymentUuid(PAYMENT_UUID))
				.thenReturn(Optional.of(processing), Optional.of(canceled));
		when(stripeCheckoutPort.retrieveCheckoutSession(SESSION_ID))
				.thenReturn(Optional.of(expiredSession()));
		when(paymentRepositoryPort.findByPaymentUuidForUpdate(PAYMENT_UUID))
				.thenReturn(Optional.of(canceled));

		CancelPaymentResult result = service.cancelPayment(PAYMENT_UUID, BUYER);

		assertThat(result.status()).isEqualTo("CANCELED");
		verify(paymentRepositoryPort, never()).update(any(), any());
	}

	@Test
	@DisplayName("취소 후 동일 거래는 신규 결제 시도를 막지 않는다")
	void canceledPaymentDoesNotBlockNewAttempt() {
		Payment canceled = canceledPayment();
		assertThat(canceled.blocksNewAttempt()).isFalse();
	}

	@Test
	@DisplayName("termsAgreedAt이 멱등 키 보존 기간 안이면 복구 허용으로 판정한다")
	void retentionHelperAllowsWithinWindow() {
		assertThat(CancelPaymentService.isWithinStripeIdempotencyRetention(TERMS_AGREED_AT, NOW)).isTrue();
		assertThat(CancelPaymentService.isWithinStripeIdempotencyRetention(
						NOW.minus(CancelPaymentService.STRIPE_IDEMPOTENCY_RETENTION), NOW))
				.isTrue();
		assertThat(CancelPaymentService.isWithinStripeIdempotencyRetention(
						NOW.minus(CancelPaymentService.STRIPE_IDEMPOTENCY_RETENTION).minusSeconds(1), NOW))
				.isFalse();
	}

	private static CheckoutSessionResult openSession() {
		return new CheckoutSessionResult(SESSION_ID, "https://checkout.stripe.com/c/pay/cs_test_1", "open", null);
	}

	private static CheckoutSessionResult expiredSession() {
		return new CheckoutSessionResult(SESSION_ID, null, "expired", null);
	}

	private static CheckoutSessionResult completeSession() {
		return new CheckoutSessionResult(SESSION_ID, null, "complete", "pi_test_1");
	}

	private static Payment readyWithoutSession() {
		return readyWithoutSession(TERMS_AGREED_AT);
	}

	private static Payment readyWithoutSession(Instant termsAgreedAt) {
		return Payment.create(
						PAYMENT_UUID,
						TRADE,
						BUYER,
						PRODUCT,
						Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
						PaymentMethod.CARD,
						PaymentProvider.STRIPE,
						"Nike Dunk Low",
						"PAYMENT",
						"2026-01",
						termsAgreedAt,
						"idem-cancel-1",
						PaymentChangeSource.USER)
				.payment();
	}

	private static Payment processingWithSession() {
		Payment payment = readyWithoutSession();
		payment.attachCheckoutSession(SESSION_ID, PaymentChangeSource.SYSTEM);
		return payment;
	}

	private static Payment canceledCopy(Payment source) {
		String sessionId = source.getProviderSessionId() == null ? SESSION_ID : source.getProviderSessionId();
		return Payment.restore(
				source.getPaymentUuid(),
				source.getTradeUuid(),
				source.getBuyerUuid(),
				source.getProductUuid(),
				source.getAmount(),
				source.getMethod(),
				source.getProvider(),
				source.getProductNameSnapshot(),
				source.getTermsCode(),
				source.getTermsVersion(),
				source.getTermsAgreedAt(),
				source.getIdempotencyKey(),
				PaymentStatus.CANCELED,
				sessionId,
				source.getProviderIntentId(),
				source.getProviderChargeId(),
				null,
				null,
				CANCELED_AT,
				null,
				null);
	}

	private static Payment canceledPayment() {
		return Payment.restore(
				PAYMENT_UUID,
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				TERMS_AGREED_AT,
				"idem-cancel-1",
				PaymentStatus.CANCELED,
				SESSION_ID,
				null,
				null,
				null,
				null,
				CANCELED_AT,
				null,
				null);
	}

	private static Payment succeededPayment() {
		return paymentIn(PaymentStatus.SUCCEEDED);
	}

	private static Payment paymentIn(PaymentStatus status) {
		Instant approvedAt = status == PaymentStatus.SUCCEEDED || status == PaymentStatus.REFUNDED
				? Instant.parse("2026-01-01T00:30:00Z")
				: null;
		Instant failedAt = status == PaymentStatus.FAILED ? Instant.parse("2026-01-01T00:30:00Z") : null;
		return Payment.restore(
				PAYMENT_UUID,
				TRADE,
				BUYER,
				PRODUCT,
				Money.of(new BigDecimal("125.00"), CurrencyCode.USD),
				PaymentMethod.CARD,
				PaymentProvider.STRIPE,
				"Nike Dunk Low",
				"PAYMENT",
				"2026-01",
				TERMS_AGREED_AT,
				"idem-cancel-1",
				status,
				SESSION_ID,
				status == PaymentStatus.READY ? null : "pi_test_1",
				status == PaymentStatus.SUCCEEDED || status == PaymentStatus.REFUNDED ? "ch_test_1" : null,
				approvedAt,
				failedAt,
				null,
				status == PaymentStatus.FAILED ? "card_declined" : null,
				status == PaymentStatus.FAILED ? "카드 거절" : null);
	}
}
