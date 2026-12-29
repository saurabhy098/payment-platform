package com.example.payment_platform.payment.repository;

import com.example.payment_platform.payment.domain.IdempotencyRecord;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Optional;

public interface IdempotencyRepository extends MongoRepository<IdempotencyRecord,String> {
    Optional<IdempotencyRecord> findByRequestHash(String requestHash);

}
