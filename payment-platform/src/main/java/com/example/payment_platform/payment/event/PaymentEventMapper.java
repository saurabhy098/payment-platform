package com.example.payment_platform.payment.event;

import com.example.payment_platform.payment.domain.Payment;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.UUID;
@Component

public class PaymentEventMapper {
    public PaymentCreatedEvent map(Payment payment){
        return PaymentCreatedEvent
                .builder()
                .merchantReference(payment.getMerchantReference())
                .amount(payment.getAmount())
                .currency(payment.getCurrency())
                .paymentMethod(payment.getPaymentMethod())
                .status(payment.getStatus())
                .eventId(UUID.randomUUID().toString())
                .eventType("PAYMENT_CREATED")
                .timestamp(Instant.now())
                .userId(payment.getUserId())
                .paymentId(payment.getPaymentId())
                .build();
    }
}
