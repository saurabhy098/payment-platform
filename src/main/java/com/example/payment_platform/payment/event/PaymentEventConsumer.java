package com.example.payment_platform.payment.event;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor

public class PaymentEventConsumer {
    private final KafkaTemplate<String, PaymentCreatedEvent> kafkaTemplate;
    @KafkaListener(topics = "payment.created",
    groupId = "payment-processing-group")
   public void consumer (PaymentCreatedEvent event){
        System.out.println(
                "Received payment event: " + event.getPaymentId());
    }
}
