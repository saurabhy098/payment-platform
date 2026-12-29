package com.example.payment_platform.payment.event;

import com.example.payment_platform.payment.enums.PaymentStatus;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.Instant;

@Data
@Builder
public class PaymentCreatedEvent {
    private String eventId;
    private  String eventType;
    private String paymentId;
    private String userId;
    private String merchantReference;
    private String paymentMethod;
    private BigDecimal amount;
    private String currency;
    private PaymentStatus status;
    private Instant timestamp;

}
