package com.example.payment_platform;

import com.example.payment_platform.payment.domain.IdempotencyRecord;
import com.example.payment_platform.payment.event.PaymentEventProducer;
import com.example.payment_platform.payment.repository.IdempotencyRepository;
import com.example.payment_platform.payment.repository.PaymentRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.RepetitionInfo;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mongodb.MongoDBContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.reset;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;

@Testcontainers
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // Disable @KafkaListener during Phase 1 so the test doesn't wait on a Kafka broker
        properties = "spring.kafka.listener.auto-startup=false"
)
class PaymentIdempotencyConcurrencyTest {

    // Starts a single mongo:8 container once for this class and auto-wires spring.mongodb.uri
    @Container
    @ServiceConnection
    static MongoDBContainer mongoDBContainer = new MongoDBContainer("mongo:8");

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private static final HttpClient HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @LocalServerPort
    private int port;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private IdempotencyRepository idempotencyRepository;

    // Mock Kafka producer so we isolate MongoDB behavior and count exact publish() calls
    @MockitoBean
    private PaymentEventProducer paymentEventProducer;

    private record CallResult(int status, String paymentId, Boolean created, String rawBody) {}

    @BeforeEach
    void setUp() {
        paymentRepository.deleteAll();
        idempotencyRepository.deleteAll();
        reset(paymentEventProducer);
    }

    @RepeatedTest(5)
    void scenario1_simultaneousIdenticalRequests_shouldCreateOnlyOnePayment(RepetitionInfo repetitionInfo)
            throws Exception {
        // 1. Warm up Tomcat + Spring MVC + MongoDB pool so Thread 1 doesn't finish late/alone
        warmUpHealthEndpoint();

        int threads = 10;
        String idempotencyKey = "idem-" + UUID.randomUUID();
        String merchantReference = "ORD-" + UUID.randomUUID();
        String requestBody = """
                {
                  "merchantReference": "%s",
                  "amount": 100.00,
                  "currency": "USD",
                  "paymentMethod": "CARD"
                }
                """.formatted(merchantReference);

        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        List<CallResult> results = new CopyOnWriteArrayList<>();

        // 2. Park all 10 threads at the starting line, then release them together
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        results.add(sendCreatePayment(idempotencyKey, requestBody));
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS), "Worker threads failed to reach start line");
            go.countDown(); // Starting gun: fire all 10 HTTP requests at once

            for (Future<?> future : futures) {
                future.get(15, TimeUnit.SECONDS);
            }
        }

        // 3. Collect evidence from HTTP responses, MongoDB, and the mocked Kafka producer
        Map<Integer, Long> statusCounts = results.stream()
                .collect(Collectors.groupingBy(CallResult::status, Collectors.counting()));
        long createdTrueCount = results.stream()
                .filter(r -> Boolean.TRUE.equals(r.created()))
                .count();
        long createdFalseCount = results.stream()
                .filter(r -> Boolean.FALSE.equals(r.created()))
                .count();
        Set<String> distinctPaymentIds = results.stream()
                .map(CallResult::paymentId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());

        long paymentCount = paymentRepository.count();
        long idempotencyCount = idempotencyRepository.count();
        String recordedPaymentId = idempotencyRepository.findById(idempotencyKey)
                .map(IdempotencyRecord::getPaymentId)
                .orElse("MISSING");
        long publishCalls = mockingDetails(paymentEventProducer).getInvocations().size();

        // Print BEFORE asserting so you see the exact corruption even when assertions fail
        System.out.printf(
                """
                --- Run %d/%d ---
                HTTP statuses     : %s
                created=true/false: %d / %d
                Distinct IDs seen : %d -> %s
                DB payments       : %d
                DB idemp records  : %d (points to: %s)
                Kafka publish()   : %d
                %n""",
                repetitionInfo.getCurrentRepetition(), repetitionInfo.getTotalRepetitions(),
                statusCounts,
                createdTrueCount, createdFalseCount,
                distinctPaymentIds.size(), distinctPaymentIds,
                paymentCount,
                idempotencyCount, recordedPaymentId,
                publishCalls
        );

        // 4. Target guarantees (expect these to FAIL on your unmodified code)
        assertAll(
                () -> assertEquals(1L, paymentCount, "Should persist exactly 1 Payment"),
                () -> assertEquals(1L, idempotencyCount, "Should persist exactly 1 IdempotencyRecord"),
                () -> assertEquals(1L, statusCounts.getOrDefault(201, 0L), "Exactly one 201 Created"),
                () -> assertEquals(threads - 1L, statusCounts.getOrDefault(200, 0L), "All retries should return 200 OK"),
                () -> assertEquals(1L, createdTrueCount, "Exactly one response with created=true"),
                () -> assertEquals(threads - 1L, createdFalseCount, "All retries with created=false"),
                () -> assertEquals(1, distinctPaymentIds.size(), "All callers must receive the same paymentId"),
                () -> assertTrue(distinctPaymentIds.contains(recordedPaymentId),
                        "IdempotencyRecord must match returned paymentId"),
                () -> assertEquals(1L, publishCalls, "Kafka event must be published exactly once")
        );
    }

    @Test
    void scenario2_sameIdempotencyKeyWithMutatedPayload_shouldReturn409AndKeepOriginalPayment() throws Exception {
        warmUpHealthEndpoint();
        String idempotencyKey="idem-"+UUID.randomUUID();
        String merchantReference="ORD-"+UUID.randomUUID();
        String originalBody= """
                {
                "merchantReference" : "%s",
                "amount" : 100.00,
                "currency" : "USD",
                "paymentMethod" : "CARD"
                }
                """.formatted(merchantReference);

        String mutatedBody= """
                {
                "merchantReference" : "%s",
                "amount" : 250.00,
                "currency" : "USD",
                "paymentMethod" : "CARD"
                }
                """.formatted(merchantReference);

        CallResult first=sendCreatePayment(idempotencyKey, originalBody);

        CallResult second=sendCreatePayment(idempotencyKey, mutatedBody);

        long paymentCount=paymentRepository.count();
        long idempotencyCount=idempotencyRepository.count();
        BigDecimal storedAmount=paymentRepository.findById(first.paymentId).orElseThrow().getAmount();
        long publishCalls=mockingDetails(paymentEventProducer).getInvocations().size();

        System.out.printf(
                """
                --- Scenario 2 ---
                First  HTTP       : %d (paymentId=%s, created=%s)
                Second HTTP       : %d (body=%s)
                DB payments       : %d (stored amount=%s)
                DB idemp records  : %d
                Kafka publish()   : %d
                %n""",
                first.status(), first.paymentId(), first.created(),
                second.status(), second.rawBody(),
                paymentCount, storedAmount,
                idempotencyCount,
                publishCalls
        );
        assertAll(
                ()->assertEquals(201, first.status()),
                ()->assertEquals(409,second.status()),
                ()-> assertEquals(1L,paymentCount),
                ()-> assertEquals(1L,idempotencyCount),
                ()-> assertEquals(0,new BigDecimal("100.00").compareTo(storedAmount)),
                () -> assertEquals(1L, publishCalls)
        );
    }


    @Test
    void scenario3_sameIdempotencyKeyWithEquivalentAmountScale_shouldReplayOriginal200() throws Exception {
        warmUpHealthEndpoint();
        String idempotencyKey="idem-"+UUID.randomUUID();
        String merchantReference="ORD-"+UUID.randomUUID();
        String originalBody= """
                {
                "merchantReference" : "%s",
                "amount" : 100,
                "currency" : "USD",
                "paymentMethod" : "CARD"
                }
                """.formatted(merchantReference);

        String equivalentBody= """
                {
                "merchantReference" : "%s",
                "amount" : 100.00,
                "currency" : "USD",
                "paymentMethod" : "CARD"
                }
                """.formatted(merchantReference);
        CallResult first=sendCreatePayment(idempotencyKey, originalBody);
        CallResult second=sendCreatePayment(idempotencyKey,equivalentBody);

        long paymentCount=paymentRepository.count();
        long idempotencyCount=idempotencyRepository.count();
        long publishCalls=mockingDetails(paymentEventProducer).getInvocations().size();
        System.out.printf(
                """
                --- Scenario 3 ---
                First  HTTP       : %d (paymentId=%s, created=%s)
                Second HTTP       : %d (paymentId=%s, created=%s, body=%s)
                DB payments       : %d
                DB idemp records  : %d
                Kafka publish()   : %d
                %n""",
                first.status(), first.paymentId(), first.created(),
                second.status(), second.paymentId(), second.created(), second.rawBody(),
                paymentCount,
                idempotencyCount,
                publishCalls
        );
        assertAll(
                ()->assertEquals(201, first.status()),
                ()->assertEquals(200,second.status()),
                ()-> assertEquals(1L,paymentCount),
                ()-> assertEquals(1L,idempotencyCount),
                ()-> assertEquals(Boolean.FALSE,second.created()),
                () -> assertEquals(1L, publishCalls)
        );

    }
    private void warmUpHealthEndpoint() throws Exception {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://localhost:" + port + "/api/v1/health"))
                .GET()
                .build();
        HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), "Health endpoint warm-up failed");
    }

    private CallResult sendCreatePayment(String idempotencyKey, String body) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/api/v1/payments"))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("Idempotency-Key", idempotencyKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();

            HttpResponse<String> response = HTTP_CLIENT.send(request, HttpResponse.BodyHandlers.ofString());
            String responseBody = response.body();

            String paymentId = null;
            Boolean created = null;
            try {
                JsonNode root = JSON_MAPPER.readTree(responseBody);
                JsonNode idNode = root.path("payment").path("paymentId");
                if (!idNode.isMissingNode() && !idNode.isNull()) {
                    paymentId = idNode.asString();
                }
                JsonNode createdNode = root.path("created");
                if (createdNode.isBoolean()) {
                    created = createdNode.asBoolean();
                }
            } catch (RuntimeException ignored) {
                // Keep rawBody intact if a 500 or non-JSON error is returned
            }

            return new CallResult(response.statusCode(), paymentId, created, responseBody);
        } catch (Exception e) {
            return new CallResult(-1, null, null, e.toString());
        }
    }
}