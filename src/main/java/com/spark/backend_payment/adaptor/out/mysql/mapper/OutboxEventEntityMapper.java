package com.spark.backend_payment.adaptor.out.mysql.mapper;

import com.spark.backend_payment.adaptor.out.mysql.entity.OutboxEventEntity;
import com.spark.backend_payment.domain.model.OutboxEvent;
import org.springframework.stereotype.Component;

@Component
public class OutboxEventEntityMapper {

	public OutboxEventEntity toEntity(OutboxEvent event) {
		return new OutboxEventEntity(
				event.getEventId().toString(),
				event.getAggregateType(),
				event.getAggregateUuid().toString(),
				event.getPartitionKey().toString(),
				event.getEventType(),
				event.getDedupeKey(),
				event.getPayload(),
				event.getOccurredAt(),
				event.getStatus(),
				event.getRetryCount());
	}
}
