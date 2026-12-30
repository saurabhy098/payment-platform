package com.example.payment_platform.payment.service;


import com.example.payment_platform.payment.domain.IdempotencyRecord;
import com.example.payment_platform.payment.domain.Payment;
import com.example.payment_platform.payment.dto.CreatePaymentRequestDto;
import com.example.payment_platform.payment.dto.PaymentCreationResult;
import com.example.payment_platform.payment.dto.PaymentDto;
import com.example.payment_platform.payment.enums.IdempotencyStatus;
import com.example.payment_platform.payment.enums.PaymentStatus;
import com.example.payment_platform.payment.event.PaymentCreatedEvent;
import com.example.payment_platform.payment.event.PaymentEventMapper;
import com.example.payment_platform.payment.event.PaymentEventProducer;
import com.example.payment_platform.payment.exception.*;
import com.example.payment_platform.payment.helper.HashingHelper;
import com.example.payment_platform.payment.mapper.PaymentMapper;
import com.example.payment_platform.payment.repository.IdempotencyRepository;
import com.example.payment_platform.payment.repository.PaymentRepository;
import org.springframework.dao.DuplicateKeyException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PaymentService {

    private final PaymentRepository paymentRepository;
    private final PaymentMapper paymentMapper;
    private final IdempotencyRepository idempotencyRepository;
    private final PaymentEventMapper paymentEventMapper;
    private final PaymentEventProducer paymentEventProducer;

    public PaymentCreationResult createPayment(CreatePaymentRequestDto paymentRequestDto, String idempotencyKey) {
        String requestHash = HashingHelper.generateRequestedHash(paymentRequestDto);

        IdempotencyRecord claim = IdempotencyRecord.builder()
                .idempotencyKey(idempotencyKey)
                .requestHash(requestHash)
                .status(IdempotencyStatus.IN_PROGRESS)
                .createdDate(Instant.now())
                .build();

        try{
            idempotencyRepository.insert(claim);
        }catch (DuplicateKeyException e){
            return resolveExistingRequest(idempotencyKey,requestHash);
        }
        boolean paymentSaved=false;
        try{
            Payment payment=paymentMapper.map(paymentRequestDto);
            Instant  createdDate = Instant.now();
            payment.setPaymentId(UUID.randomUUID().toString());
            payment.setUserId("User-11223344");
            payment.setCreatedAt(createdDate);
            payment.setUpdatedAt(createdDate);

            try{
                paymentRepository.insert(payment);
                paymentSaved=true;
            }catch (DuplicateKeyException e){
                throw new DuplicatePaymentException("Record already exists");
            }
            claim.setPaymentId(payment.getPaymentId());
            claim.setStatus(IdempotencyStatus.COMPLETED);
            idempotencyRepository.save(claim);

            PaymentCreatedEvent paymentCreatedEvent=paymentEventMapper.map(payment);
            paymentEventProducer.publish(paymentCreatedEvent);
            return new PaymentCreationResult(payment,true);
        }catch (RuntimeException e){
            if (!paymentSaved) {
            idempotencyRepository.deleteById(idempotencyKey);
        }
            throw e;
        }
    }

    private PaymentCreationResult resolveExistingRequest(String idempotencyKey, String requestHash) {
        int maxAttempts = 40;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            Optional<IdempotencyRecord> idempotencyRecord = idempotencyRepository.findById(idempotencyKey);
            if (idempotencyRecord.isEmpty()) {
                throw new IllegalStateException("Previous request for this idempotency key failed; please retry");
            }
            IdempotencyRecord existing = idempotencyRecord.get();
            if (!existing.getRequestHash().equals(requestHash)) {
                throw new IdempotencyKeyReuseException("Idempotency key is being reused");

            }
            if (existing.getStatus() == IdempotencyStatus.COMPLETED) {
                Payment payment = paymentRepository.findById(existing.getPaymentId()).orElseThrow(() -> new IdempotencyRecordInconsistencyException(
                        "The idempotency record exists, but the payment referenced by it cannot be found."));
                return new PaymentCreationResult(payment, false);
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for payment completion", e);
            }
        }
        throw new IllegalStateException("Payment with this idempotency key is still in progress; retry shortly");

    }

    public PaymentDto findPayment(String paymentId) {
        Optional<Payment> paymentExists = paymentRepository.findById(paymentId);
        if (paymentExists.isEmpty()) {
            throw new NoPaymentFoundException("Payment not found");
        }
        return paymentMapper.map(paymentExists.get());
    }

    public List<PaymentDto> findAllPayments() {
        List<Payment> paymentExists = paymentRepository.findAll();
        return paymentExists.stream().map(paymentMapper::map).toList();
    }

    public PaymentDto cancelPayment(String paymentId) {
        Optional<Payment> paymentExists = paymentRepository.findById(paymentId);
        if (paymentExists.isEmpty()) {
            throw new NoPaymentFoundException("Payment not found");
        }
        if (PaymentStatus.CREATED.equals(paymentExists.get().getStatus())) {
            paymentExists.get().changeStatus(PaymentStatus.CANCELLED);
            paymentExists.get().setUpdatedAt(Instant.now());
            return paymentMapper.map(paymentRepository.save(paymentExists.get()));
        } else {
            throw new InvalidPaymentStateException("Payment exists but cannot be cancelled due to its state");

        }
    }
}


