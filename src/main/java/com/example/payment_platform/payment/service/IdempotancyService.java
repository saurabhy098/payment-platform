package com.example.payment_platform.payment.service;

import com.example.payment_platform.payment.domain.IdempotencyRecord;
import org.springframework.stereotype.Service;

import java.time.Instant;

@Service
public class IdempotancyService {
    public IdempotencyRecord createIdempotancyRecord(IdempotencyRecord idempotancyRecord){
      return  IdempotencyRecord.builder()
                .idempotencyKey(idempotancyRecord.getIdempotencyKey())
                .paymentId(idempotancyRecord.getPaymentId())
              .createdDate(Instant.now())
              .requestHash(idempotancyRecord.getRequestHash())
        .build();
    }
}
