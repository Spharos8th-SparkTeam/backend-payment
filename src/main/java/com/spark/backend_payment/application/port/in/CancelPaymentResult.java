package com.spark.backend_payment.application.port.in;

import java.time.Instant;
import java.util.UUID;

public record CancelPaymentResult(UUID paymentUuid, String status, Instant canceledAt) {}
