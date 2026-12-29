package com.example.payment_platform.payment.event;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class PaymentEventProducer {
   private final KafkaTemplate<String, PaymentCreatedEvent> kafkaTemplate;
public void publish(PaymentCreatedEvent event){
    kafkaTemplate.send("payment.created",event.getPaymentId(), event);

}
}
