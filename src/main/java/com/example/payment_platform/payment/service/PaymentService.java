package com.example.payment_platform.payment.service;


import com.example.payment_platform.payment.domain.IdempotencyRecord;
import com.example.payment_platform.payment.domain.Payment;
import com.example.payment_platform.payment.dto.CreatePaymentRequestDto;
import com.example.payment_platform.payment.dto.PaymentCreationResult;
import com.example.payment_platform.payment.dto.PaymentDto;
import com.example.payment_platform.payment.enums.PaymentStatus;
import com.example.payment_platform.payment.event.PaymentCreatedEvent;
import com.example.payment_platform.payment.event.PaymentEventMapper;
import com.example.payment_platform.payment.event.PaymentEventProducer;
import com.example.payment_platform.payment.exception.*;
import com.example.payment_platform.payment.helper.HashingHelper;
import com.example.payment_platform.payment.mapper.PaymentMapper;
import com.example.payment_platform.payment.repository.IdempotencyRepository;
import com.example.payment_platform.payment.repository.PaymentRepository;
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
    private final IdempotencyRepository idempotancyRepository;
    private final PaymentEventMapper paymentEventMapper;
    private final PaymentEventProducer  paymentEventProducer;
    public PaymentCreationResult createPayment(CreatePaymentRequestDto paymentRequestDto, String idempotencyKey) {
        PaymentCreationResult paymentCreationResult = new PaymentCreationResult();
      Optional<IdempotencyRecord> idempotencyRecord = idempotancyRepository.findById(idempotencyKey);
      String requestHash =HashingHelper.generateRequestedHash(paymentRequestDto);

        if(idempotencyRecord.isPresent()){

            if(idempotencyRecord.get().getRequestHash().equals(requestHash)){

                String duplicatePayment=  idempotencyRecord.get().getPaymentId();
                Optional<Payment> paymentExists=paymentRepository.findById(duplicatePayment);

                if(paymentExists.isPresent()) {
                    paymentCreationResult.setCreated(false);
                    paymentCreationResult.setPayment(paymentExists.get());
                    return paymentCreationResult;
                }
                else{
                    throw new IdempotencyRecordInconsistencyException("The idempotency record exists, but the payment referenced by it cannot be found.");
                }
            }else{
                throw new IdempotencyKeyReuseException("Idempotency key is being reused");
            }
        }
        Optional<Payment> existingPayment=paymentRepository.findByMerchantReference(paymentRequestDto.getMerchantReference());
        if(existingPayment.isPresent() ){
        throw new DuplicatePaymentException("Record already exists");
    }
        Payment payment=  paymentMapper.map(paymentRequestDto);
        Instant now = Instant.now();

        payment.setPaymentId(UUID.randomUUID().toString());
        payment.setUserId("User-11223344");
        payment.setCreatedAt(now);
        payment.setUpdatedAt(now);

        payment =  paymentRepository.save(payment);

        IdempotencyRecord record =new IdempotencyRecord();

        record.setIdempotencyKey(idempotencyKey);
        record.setPaymentId(payment.getPaymentId());
        record.setCreatedDate(Instant.now());
        record.setRequestHash(requestHash);

        idempotancyRepository.save(record);
        paymentCreationResult.setPayment(payment);

        PaymentCreatedEvent paymentKafkaEvent;
        paymentKafkaEvent= paymentEventMapper.map(payment);
        paymentEventProducer.publish(paymentKafkaEvent);
        paymentCreationResult.setCreated(true);
        return paymentCreationResult;
    }
    public PaymentDto findPayment(String paymentId){
        Optional<Payment> paymentExists=paymentRepository.findById(paymentId);
        if(paymentExists.isEmpty()){
            throw new NoPaymentFoundException("Payment not found");
        }
        return paymentMapper.map(paymentExists.get());
    }

    public List<PaymentDto> findAllPayments(){
        List<Payment> paymentExists=paymentRepository.findAll();
        return paymentExists.stream().map(paymentMapper::map).toList();
    }

    public PaymentDto cancelPayment(String paymentId){
        Optional<Payment> paymentExists=paymentRepository.findById(paymentId);
        if(paymentExists.isEmpty()){
            throw new NoPaymentFoundException("Payment not found");
        }
        if(PaymentStatus.CREATED.equals(paymentExists.get().getStatus())){
            paymentExists.get().changeStatus(PaymentStatus.CANCELLED);
            paymentExists.get().setUpdatedAt(Instant.now());
            return paymentMapper.map(paymentRepository.save(paymentExists.get()));
        }
        else
        {
            throw new InvalidPaymentStateException("Payment exists but cannot be cancelled due to its state");

        }
    }
}


