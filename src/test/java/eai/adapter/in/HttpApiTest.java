package eai.adapter.in;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import eai.adapter.out.JdbcOrderStore;
import eai.adapter.out.JdbcShipmentStore;
import eai.config.AppConfig;
import eai.flow.AccountingFileSender;
import eai.flow.AccountingFlow;
import eai.flow.FileSendException;
import eai.flow.OrderFlow;
import eai.flow.OrderStore;
import eai.flow.ShipmentFlow;
import eai.flow.StoreException;
import eai.flow.StoreException.Kind;
import eai.flow.StoreFactory;
import eai.flow.WrappedStore;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.HistoryStore;
import eai.history.Reservation;
import eai.history.WrappedHistory;
import eai.local.LocalTables;
import eai.local.SampleOrders;
import eai.model.Order;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 진짜 HTTP로 보내 docs/api.md의 응답과, 연결이 끊기거나 멈춘 경우를 확인한다. */
class HttpApiTest {

    private static final Charset MS949 = Charset.forName("MS949");
    private static final AppConfig.Database DB =
            new AppConfig.Database("jdbc:h2:mem:http-api;MODE=Oracle", "tester", "test-password");
    private static final AppConfig.Database SHIPMENT_DB =
            new AppConfig.Database("jdbc:h2:mem:http-api-shipments;MODE=Oracle", "tester", "test-password");
    private static final String HONG = "<HEADER><USER_ID>U1</USER_ID><NAME>홍길동</NAME><ADDRESS>서울</ADDRESS></HEADER>";
    private static final String TWO_ITEMS = HONG + item("U1", "I1") + item("U1", "I2");
    /** build.gradle이 테스트에서만 짧게 줄인다. */
    private static final int BODY_SECONDS = Integer.getInteger("sun.net.httpserver.maxReqTime", 30);

    /** 기본 설정과 같다. 두 개는 회계 요청과 이력 조회에 남겨 주문은 네 개까지 함께 받는다. */
    private static final int THREADS = 6;

    private static final AccountingFileSender UPLOADED = (fileName, content) -> {
    };

    private static final Duration SHUTDOWN_LIMIT = Duration.ofSeconds(60);

    @TempDir
    Path dir;

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection orderDb;
    private H2HistoryStore history;
    private HttpApi api;
    private final HttpClient client = HttpClient.newHttpClient();

    @BeforeEach
    void open() throws Exception {
        orderDb = LocalTables.openOrders(DB);
        history = H2HistoryStore.open(dir.resolve("history"));
        serve(new OrderFlow(HttpApiTest::openStore, history));
    }

    @AfterEach
    void close() throws Exception {
        client.close();
        api.close(SHUTDOWN_LIMIT);
        history.close();
        orderDb.close();
    }

    // 응답

    @Test
    void 샘플을_보내면_201과_주문_번호와_제외_목록을_돌려준다() throws Exception {
        HttpResponse<String> response = post("/orders", SampleOrders.eucKr());
        JsonNode body = json(response);

        assertEquals(201, response.statusCode());
        assertEquals("application/json", response.headers().firstValue("Content-Type").orElse(""));
        assertFalse(body.get("txId").asText().isEmpty());
        assertFalse(body.get("alreadySaved").asBoolean());
        assertEquals(63, body.get("savedCount").asInt());
        assertEquals(63, body.get("orderIds").size());
        assertEquals("A001", body.get("orderIds").get(0).asText());
        assertEquals(7, body.get("excluded").size());
        JsonNode excluded = body.get("excluded").get(0);
        assertEquals("USER99", excluded.get("userId").asText());
        assertEquals("ITEM10", excluded.get("itemId").asText());
        assertFalse(excluded.get("reason").asText().isEmpty());
        assertEquals(63, savedOrders().size());
    }

    @Test
    void 저장이_끝난_XML을_다시_보내면_409와_기존_번호를_주고_force면_새로_저장한다() throws Exception {
        String firstTxId = json(post("/orders", TWO_ITEMS)).get("txId").asText();

        for (String path : List.of("/orders", "/orders?force=false")) {
            HttpResponse<String> again = post(path, TWO_ITEMS);
            assertError(409, "DUPLICATE_REQUEST", again);
            assertEquals(firstTxId, json(again).get("previousTxId").asText());
            assertEquals(List.of("A001", "A002"), orderIds(again));
            assertEquals(2, savedOrders().size());
        }

        HttpResponse<String> forced = post("/orders?force=true", TWO_ITEMS);
        assertEquals(201, forced.statusCode());
        assertEquals(List.of("A003", "A004"), orderIds(forced));
    }

    @Test
    void 커밋_결과를_모르면_RESULT_UNKNOWN이고_다시_보내면_같은_번호로_201이다() throws Exception {
        serve(new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public void insertAll(List<Order> orders) throws StoreException {
                super.insertAll(orders);
                throw new StoreException(Kind.COMMIT_UNKNOWN, "만든 오류");
            }
        }, history));
        HttpResponse<String> unknown = post("/orders", TWO_ITEMS);
        assertError(500, "RESULT_UNKNOWN", unknown);
        assertTrue(json(unknown).get("message").asText().contains("A001~A002"), unknown.body());

        serve(new OrderFlow(HttpApiTest::openStore, history));
        HttpResponse<String> again = post("/orders", TWO_ITEMS);
        assertEquals(201, again.statusCode());
        assertTrue(json(again).get("alreadySaved").asBoolean());
        assertEquals(List.of("A001", "A002"), orderIds(again));
        assertEquals(2, savedOrders().size());
    }

    @Test
    void 읽을_수_없는_XML은_400이고_저장하지_않는다() throws Exception {
        List<byte[]> bodies = List.of(
                (HONG + "<ITEM><USER_ID>U1").getBytes(MS949),
                new byte[] {(byte) 0xFF, (byte) 0xFF},
                TWO_ITEMS.getBytes(StandardCharsets.UTF_8),
                ("<!DOCTYPE a []>" + TWO_ITEMS).getBytes(MS949),
                (TWO_ITEMS + "<ORDER></ORDER>").getBytes(MS949),
                (HONG + "<EXTRA>" + item("U1", "I1") + "</EXTRA>").getBytes(MS949));
        for (byte[] body : bodies) {
            assertError(400, "INVALID_XML", post("/orders", body));
        }
        assertEquals(0, savedOrders().size());
    }

    @Test
    void 저장할_상품이_없으면_400과_제외_목록을_돌려준다() throws Exception {
        HttpResponse<String> response = post("/orders", HONG + item("U9", "I1"));

        assertError(400, "NO_VALID_ITEM", response);
        assertEquals("U9", json(response).get("excluded").get(0).get("userId").asText());
    }

    @Test
    void 저장이_끝난_XML을_다시_보내면_409에도_제외_목록이_있다() throws Exception {
        String xml = HONG + item("U1", "I1") + item("U9", "I2");
        JsonNode first = json(post("/orders", xml)).get("excluded");

        HttpResponse<String> again = post("/orders", xml);

        assertError(409, "DUPLICATE_REQUEST", again);
        assertEquals(1, first.size());
        assertEquals(first, json(again).get("excluded"));
    }

    @ParameterizedTest
    @EnumSource(value = Step.class, names = {"RECEIVE", "RESERVE_ID"})
    void 시작_이력이나_번호_예약을_남기지_못하면_503이고_저장하지_않는다(Step step) throws Exception {
        serve(new OrderFlow(HttpApiTest::openStore, new WrappedHistory(history) {
            @Override
            public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                if (entries.getFirst().step() == step) {
                    throw new HistoryException("만든 오류", null);
                }
                super.recordAll(entries);
            }
        }));

        assertError(503, "HISTORY_UNAVAILABLE", post("/orders", TWO_ITEMS));
        assertEquals(0, savedOrders().size());
    }

    @Test
    void 주문_DB_오류는_500이고_예상하지_못한_예외도_JSON으로_답한다() throws Exception {
        serve(new OrderFlow(() -> {
            throw new StoreException(Kind.CONNECTION, "만든 오류");
        }, history));
        assertError(500, "ORDER_SAVE_FAILED", post("/orders", TWO_ITEMS));

        serve(new OrderFlow(HttpApiTest::openStore, new WrappedHistory(history) {
            @Override
            public Optional<Reservation> findLastReservation(String bodyHash) {
                throw new IllegalStateException("밖으로 나가면 안 되는 내용");
            }
        }));
        HttpResponse<String> response = post("/orders", TWO_ITEMS);
        assertError(500, "INTERNAL_ERROR", response);
        assertFalse(response.body().contains("밖으로"), response.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"force=yes", "force=", "force", "force=TRUE", "force=true&force=false"})
    void force_값이_잘못되면_400이고_처리하지_않는다(String query) throws Exception {
        assertError(400, "INVALID_PARAMETER", post("/orders?" + query, TWO_ITEMS));
        assertNothingProcessed();
    }

    @Test
    void 본문이_5MB를_넘으면_다_보낸_쪽에_413으로_답하고_딱_5MB면_처리한다() throws Exception {
        int limit = 5 * 1024 * 1024;
        assertError(413, "BODY_TOO_LARGE", post("/orders", padded(limit + 1)));
        // HttpClient는 보내면서 응답도 읽는다. 다 보낸 뒤에야 읽는 쪽도 연결 오류 대신 응답을 받아야 한다.
        try (Socket socket = connect()) {
            socket.getOutputStream().write(head("Content-Length: " + limit * 4));
            socket.getOutputStream().write(padded(limit * 4));
            String status = new String(socket.getInputStream().readNBytes(12), StandardCharsets.US_ASCII);
            assertEquals("HTTP/1.1 413", status);
        }
        assertNothingProcessed();

        assertEquals(201, post("/orders", padded(limit)).statusCode());
    }

    @Test
    void 없는_주소는_404이고_지원하지_않는_메서드는_405이다() throws Exception {
        for (String path : List.of("/", "/order", "/orders/", "/orders/A001")) {
            assertError(404, "NOT_FOUND", post(path, TWO_ITEMS));
        }
        HttpResponse<String> get = get("/orders");
        assertError(405, "METHOD_NOT_ALLOWED", get);
        assertEquals("POST", get.headers().firstValue("Allow").orElse(""));
        HttpRequest head = HttpRequest.newBuilder(uri("/orders")).HEAD().build();
        assertEquals(405, client.send(head, BodyHandlers.ofString()).statusCode());
        assertNothingProcessed();
    }

    @Test
    void 같은_XML을_동시에_보내면_하나만_201이고_나머지는_409이다() throws Exception {
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            futures.add(client.sendAsync(orders(TWO_ITEMS.getBytes(MS949)), BodyHandlers.ofString()));
        }
        List<Integer> statuses = new ArrayList<>();
        for (CompletableFuture<HttpResponse<String>> future : futures) {
            statuses.add(future.get(30, TimeUnit.SECONDS).statusCode());
        }
        statuses.sort(null);
        assertEquals(List.of(201, 409, 409, 409), statuses);
        assertEquals(2, savedOrders().size());
    }

    /** 주문은 한 줄로 기다리므로 막지 않으면 스레드를 모두 차지해, 원인을 찾을 이력 조회까지 끊긴다. */
    @Test
    void 주문_DB가_멈춘_동안_주문이_겹쳐도_이력_조회와_회계_요청에_답한다() throws Exception {
        CountDownLatch resume = new CountDownLatch(1);
        serve(new OrderFlow(() -> {
            await(resume);
            return openStore();
        }, history));
        List<byte[]> bodies = new ArrayList<>();
        List<CompletableFuture<HttpResponse<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < THREADS; i++) {
                bodies.add((HONG + item("U1", "I" + i)).getBytes(MS949));
                futures.add(client.sendAsync(orders(bodies.get(i)), BodyHandlers.ofString()));
            }
            long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
            while (futures.stream().filter(CompletableFuture::isDone).count() < 2 && System.nanoTime() < deadline) {
                sleep(Duration.ofMillis(20));
            }

            assertEquals(200, client.sendAsync(HttpRequest.newBuilder(
                    uri("/history?result=FAIL&date=" + today())).build(), BodyHandlers.ofString())
                    .get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(200, client.sendAsync(HttpRequest.newBuilder(uri("/accounting-files"))
                    .POST(BodyPublishers.noBody()).build(), BodyHandlers.ofString())
                    .get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(2, futures.stream().filter(CompletableFuture::isDone).count());
        } finally {
            resume.countDown();
        }

        int busy = 0;
        for (int i = 0; i < THREADS; i++) {
            HttpResponse<String> response = futures.get(i).get(30, TimeUnit.SECONDS);
            if (response.statusCode() != 201) {
                assertError(503, "ORDER_BUSY", response);
                assertEquals(201, post("/orders", bodies.get(i)).statusCode());
                busy++;
            }
        }
        assertEquals(2, busy);
        assertEquals(THREADS, savedOrders().size());
    }

    // 회계 파일

    @Test
    void 회계_파일을_요청하면_201과_파일명과_주문_건수를_돌려준다() throws Exception {
        post("/orders", TWO_ITEMS);

        HttpResponse<String> response = post("/accounting-files", "");

        assertEquals(201, response.statusCode(), response.body());
        JsonNode body = json(response);
        assertFalse(body.get("txId").asText().isEmpty());
        assertTrue(body.get("fileName").asText().startsWith("주문목록_홍길동_"), response.body());
        assertEquals(2, body.get("orderCount").asInt());
    }

    @Test
    void 주문이_없으면_파일명_없이_200이다() throws Exception {
        HttpResponse<String> response = post("/accounting-files", "");

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(json(response).get("fileName").isNull());
        assertEquals(0, json(response).get("orderCount").asInt());
    }

    @Test
    void 회계_파일을_올리지_못하면_원인마다_다른_코드로_답한다() throws Exception {
        post("/orders", TWO_ITEMS);
        serveAccounting(HttpApiTest::openStore, (fileName, content) -> {
            throw new FileSendException(FileSendException.Kind.NOT_COMPLETED, "만든 오류");
        });
        assertError(502, "FTP_UPLOAD_FAILED", post("/accounting-files", ""));

        serveAccounting(HttpApiTest::openStore, (fileName, content) -> {
            throw new FileSendException(FileSendException.Kind.UNKNOWN, "만든 오류");
        });
        HttpResponse<String> unknown = post("/accounting-files", "");
        assertError(502, "FTP_RESULT_UNKNOWN", unknown);
        assertTrue(json(unknown).get("message").asText().contains("주문목록_홍길동_"), unknown.body());

        serveAccounting(() -> {
            throw new StoreException(Kind.CONNECTION, "만든 오류");
        }, UPLOADED);
        assertError(500, "ORDER_READ_FAILED", post("/accounting-files", ""));

        serveAccounting(() -> {
            throw new IllegalStateException("밖으로 나가면 안 되는 내용");
        }, UPLOADED);
        HttpResponse<String> unexpected = post("/accounting-files", "");
        assertError(500, "INTERNAL_ERROR", unexpected);
        assertFalse(unexpected.body().contains("밖으로"), unexpected.body());
    }

    /** 회계 요청이 몇 개 겹쳐도 하나만 차지해야 주문을 받을 수 있다. */
    @Test
    void FTP가_멈춘_동안_회계_요청이_겹쳐도_주문은_바로_받는다() throws Exception {
        post("/orders", TWO_ITEMS);
        CountDownLatch uploading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        serveAccounting(HttpApiTest::openStore, (fileName, content) -> {
            uploading.countDown();
            await(resume);
        });
        HttpRequest accounting =
                HttpRequest.newBuilder(uri("/accounting-files")).POST(BodyPublishers.noBody()).build();
        CompletableFuture<HttpResponse<String>> first = client.sendAsync(accounting, BodyHandlers.ofString());
        try {
            await(uploading);
            List<CompletableFuture<HttpResponse<String>>> others = new ArrayList<>();
            for (int i = 0; i < THREADS; i++) {
                others.add(client.sendAsync(accounting, BodyHandlers.ofString()));
            }
            for (CompletableFuture<HttpResponse<String>> other : others) {
                assertError(409, "ACCOUNTING_IN_PROGRESS", other.get(10, TimeUnit.SECONDS));
            }
            HttpResponse<String> order = client.sendAsync(
                    orders((HONG + item("U1", "I3")).getBytes(MS949)), BodyHandlers.ofString()).get(10, TimeUnit.SECONDS);
            assertEquals(201, order.statusCode(), order.body());
            assertFalse(first.isDone());
        } finally {
            resume.countDown();
        }
        assertEquals(201, first.get(30, TimeUnit.SECONDS).statusCode());
    }

    @Test
    void 회계_파일_주소도_POST만_받는다() throws Exception {
        assertError(405, "METHOD_NOT_ALLOWED", get("/accounting-files"));
        assertNothingProcessed();
    }

    // 이력 조회

    @Test
    void 주문_하나의_저장과_회계_전달과_배송_전달이_시간_순서로_나온다() throws Exception {
        String savedTxId = json(post("/orders", TWO_ITEMS)).get("txId").asText();
        String fileName = json(post("/accounting-files", "")).get("fileName").asText();
        try (Connection shipmentDb = LocalTables.openShipments(SHIPMENT_DB)) {
            new ShipmentFlow(HttpApiTest::openStore,
                    () -> JdbcShipmentStore.open(SHIPMENT_DB, LocalTables.TIMEOUTS, "MY-KEY"), history).deliver();
        }

        HttpResponse<String> response = get("/orders/A001/history");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode items = json(response).get("items");
        List<String> steps = new ArrayList<>();
        items.forEach(item -> steps.add(
                item.get("ifId").asText() + " " + item.get("step").asText() + " " + item.get("result").asText()));
        assertEquals(List.of("IF-01 SAVE_ORDER SUCCESS", "IF-02 UPLOAD_FTP SUCCESS",
                "IF-03 SAVE_SHIPMENT SUCCESS", "IF-03 UPDATE_STATUS SUCCESS"), steps);
        items.forEach(item -> assertEquals("A001", item.get("orderId").asText()));
        assertEquals(savedTxId, items.get(0).get("txId").asText());
        assertEquals(fileName, items.get(1).get("refValue").asText());
    }

    @Test
    void 이력_항목은_없는_값도_null로_넣고_시각에_한국_시간대를_붙인다() throws Exception {
        history.record(new HistoryEntry("tx-1", Step.SAVE_SHIPMENT, Result.SUCCESS, "A001", "A001", null,
                LocalDateTime.of(2026, 12, 24, 15, 5)));

        assertEquals("{\"items\":[{\"txId\":\"tx-1\",\"ifId\":\"IF-03\",\"orderId\":\"A001\",\"step\":\"SAVE_SHIPMENT\","
                + "\"result\":\"SUCCESS\",\"refValue\":\"A001\",\"message\":null,"
                + "\"createdAt\":\"2026-12-24T15:05:00+09:00\"}]}", get("/orders/A001/history").body());
    }

    @Test
    void 주문자가_없는_상품과_상품이_없는_주문자를_날짜별_조회에서_찾는다() throws Exception {
        post("/orders", SampleOrders.eucKr());

        JsonNode failed = json(get("/history?result=FAIL&date=" + today())).get("items");
        assertEquals(7, failed.size());
        assertEquals("VALIDATE", failed.get(0).get("step").asText());
        assertEquals("USER99/ITEM10", failed.get(0).get("refValue").asText());
        assertTrue(failed.get(0).get("orderId").isNull());
        assertFalse(failed.get(0).get("message").asText().isEmpty());

        assertEquals(4, json(get("/history?date=" + today() + "&result=SKIP")).get("items").size());
    }

    @Test
    void 이력이_없는_주문은_404이고_결과가_없는_날짜는_빈_목록이다() throws Exception {
        post("/orders", TWO_ITEMS);

        for (String path : List.of("/orders/A003/history", "/orders/a001/history", "/orders/%EA%B0%80/history")) {
            assertError(404, "HISTORY_NOT_FOUND", get(path));
        }
        HttpResponse<String> none = get("/history?result=SUCCESS&date=" + today().minusDays(1));
        assertEquals(200, none.statusCode(), none.body());
        assertEquals("{\"items\":[]}", none.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?", "?result=FAIL", "?date=2026-12-24", "?result=&date=2026-12-24",
            "?result=fail&date=2026-12-24", "?result=ERROR&date=2026-12-24", "?result=FAIL&date=",
            "?result=FAIL&date=2026-02-30", "?result=FAIL&date=20261224", "?result=FAIL&date=2026-12-24T00:00",
            "?result=FAIL&date=%2B999999999-12-31", "?result=FAIL&date=+999999999-12-31",
            "?result=FAIL&date=-9999-01-01", "?result=FAIL&result=SKIP&date=2026-12-24",
            "?result=FAIL&date=2026-12-24&date=2026-12-25"})
    void 조회_조건이_없거나_잘못되면_400이다(String query) throws Exception {
        assertError(400, "INVALID_PARAMETER", get("/history" + query));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0000-01-01", "9999-12-31"})
    void 형식이_맞는_날짜는_아주_멀어도_조회한다(String date) throws Exception {
        assertEquals("{\"items\":[]}", get("/history?result=FAIL&date=" + date).body());
    }

    @Test
    void 이력_DB를_조회할_수_없으면_503이다() throws Exception {
        serveHistory(new WrappedHistory(history) {
            @Override
            public List<HistoryEntry> findByOrderId(String orderId) throws HistoryException {
                throw new HistoryException("만든 오류", null);
            }

            @Override
            public List<HistoryEntry> findByResult(Result result, LocalDate date) throws HistoryException {
                throw new HistoryException("만든 오류", null);
            }
        });

        assertError(503, "HISTORY_UNAVAILABLE", get("/orders/A001/history"));
        assertError(503, "HISTORY_UNAVAILABLE", get("/history?result=FAIL&date=2026-12-24"));
    }

    @Test
    void 이력_주소는_GET만_받고_비슷한_주소는_404이다() throws Exception {
        for (String path : List.of("/history?result=FAIL&date=2026-12-24", "/orders/A001/history")) {
            HttpResponse<String> response = post(path, "");
            assertError(405, "METHOD_NOT_ALLOWED", response);
            assertEquals("GET", response.headers().firstValue("Allow").orElse(""));
        }
        for (String path : List.of("/orders//history", "/orders/history", "/orders/A001/B/history",
                "/orders/A001/history/", "/history/")) {
            assertError(404, "NOT_FOUND", get(path));
        }
    }

    // 끊기거나 멈춘 연결

    /** 잘린 본문도 그대로는 올바른 XML이다. 처리하면 전체를 다시 보냈을 때 첫 상품이 중복된다. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void 본문이_ITEM_바로_뒤에서_끊기면_저장하지_않고_다시_보내면_한_번만_저장한다(boolean chunked) throws Exception {
        byte[] full = TWO_ITEMS.getBytes(MS949);
        byte[] cut = (HONG + item("U1", "I1")).getBytes(MS949);
        try (Socket socket = connect()) {
            OutputStream out = socket.getOutputStream();
            if (chunked) {
                out.write(head("Transfer-Encoding: chunked"));
                out.write((Integer.toHexString(cut.length) + "\r\n").getBytes(StandardCharsets.US_ASCII));
                out.write(cut);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            } else {
                out.write(head("Content-Length: " + full.length));
                out.write(cut);
            }
            socket.shutdownOutput();
            assertClosedWithoutResponse(socket);
        }
        assertNothingProcessed();

        assertEquals(List.of("A001", "A002"), orderIds(post("/orders", full)));
        assertEquals(2, savedOrders().size());
    }

    @Test
    void 본문을_보내다_멈춘_요청은_시간_제한_뒤에_끊는다() throws Exception {
        try (Socket socket = connect()) {
            socket.getOutputStream().write(head("Content-Length: 1000"));
            socket.getOutputStream().write(TWO_ITEMS.getBytes(MS949), 0, 50);
            socket.setSoTimeout((BODY_SECONDS + 10) * 1000);
            assertClosedWithoutResponse(socket);
        }
        assertNothingProcessed();
    }

    @Test
    void 처리가_시간_제한보다_오래_걸려도_끊지_않는다() throws Exception {
        serve(new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public void insertAll(List<Order> orders) throws StoreException {
                sleep(Duration.ofSeconds(BODY_SECONDS + 3));
                super.insertAll(orders);
            }
        }, history));

        assertEquals(201, post("/orders", TWO_ITEMS).statusCode());
    }

    @Test
    void 종료하면_처리_중인_요청이_이력을_남기고_응답할_때까지_기다린다() throws Exception {
        CountDownLatch saving = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        serve(new OrderFlow(() -> new WrappedStore(openStore()) {
            @Override
            public void insertAll(List<Order> orders) throws StoreException {
                saving.countDown();
                await(resume);
                super.insertAll(orders);
            }
        }, history));
        CompletableFuture<HttpResponse<String>> response =
                client.sendAsync(orders(TWO_ITEMS.getBytes(MS949)), BodyHandlers.ofString());
        await(saving);

        CompletableFuture<Void> closing = CompletableFuture.runAsync(() -> api.close(SHUTDOWN_LIMIT));
        sleep(Duration.ofMillis(500));
        assertFalse(closing.isDone());
        resume.countDown();

        assertEquals(201, response.get(30, TimeUnit.SECONDS).statusCode());
        closing.get(30, TimeUnit.SECONDS);
        assertEquals(3, history.findByResult(Result.SUCCESS, today()).stream()
                .filter(entry -> entry.step() == Step.SAVE_ORDER).count());
    }

    // 도우미

    private void serve(OrderFlow orders) throws IOException {
        serve(orders, accounting(HttpApiTest::openStore, UPLOADED));
    }

    private void serveAccounting(StoreFactory<OrderStore> stores, AccountingFileSender sender) throws IOException {
        serve(new OrderFlow(HttpApiTest::openStore, history), accounting(stores, sender));
    }

    private AccountingFlow accounting(StoreFactory<OrderStore> stores, AccountingFileSender sender) {
        return new AccountingFlow(stores, sender, history, "홍길동", 1);
    }

    private void serveHistory(HistoryStore queried) throws IOException {
        serve(new OrderFlow(HttpApiTest::openStore, history), accounting(HttpApiTest::openStore, UPLOADED), queried);
    }

    private void serve(OrderFlow orders, AccountingFlow accounting) throws IOException {
        serve(orders, accounting, history);
    }

    private void serve(OrderFlow orders, AccountingFlow accounting, HistoryStore queried) throws IOException {
        if (api != null) {
            api.close(SHUTDOWN_LIMIT);
        }
        api = HttpApi.start(0, THREADS, orders, accounting, queried);
    }

    private static OrderStore openStore() throws StoreException {
        return JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, "MY-KEY");
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + api.port() + path);
    }

    private HttpRequest orders(byte[] body) {
        return HttpRequest.newBuilder(uri("/orders")).POST(BodyPublishers.ofByteArray(body)).build();
    }

    private HttpResponse<String> post(String path, String xml) throws Exception {
        return post(path, xml.getBytes(MS949));
    }

    private HttpResponse<String> post(String path, byte[] body) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).POST(BodyPublishers.ofByteArray(body)).build(),
                BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path) throws Exception {
        return client.send(HttpRequest.newBuilder(uri(path)).build(), BodyHandlers.ofString());
    }

    private static LocalDate today() {
        return LocalDate.now(ZoneId.of("Asia/Seoul"));
    }

    private Socket connect() throws IOException {
        Socket socket = new Socket(InetAddress.getLoopbackAddress(), api.port());
        socket.setSoTimeout(10_000);
        return socket;
    }

    private static byte[] head(String bodyHeader) {
        return ("POST /orders HTTP/1.1\r\nHost: localhost\r\n" + bodyHeader + "\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII);
    }

    private static void assertClosedWithoutResponse(Socket socket) throws IOException {
        try {
            assertEquals(-1, socket.getInputStream().read());
        } catch (SocketException reset) {
            // 서버가 읽지 않은 데이터를 남기고 닫으면 끝 대신 연결 재설정으로 보인다.
        }
    }

    private static void assertError(int status, String code, HttpResponse<String> response) throws IOException {
        assertEquals(status, response.statusCode(), response.body());
        JsonNode body = json(response);
        assertEquals(code, body.get("code").asText());
        assertFalse(body.get("txId").asText().isEmpty());
        assertFalse(body.get("message").asText().isEmpty());
    }

    private void assertNothingProcessed() throws Exception {
        assertEquals(0, savedOrders().size());
        for (Result result : Result.values()) {
            assertEquals(List.of(), history.findByResult(result, today()));
        }
    }

    private static JsonNode json(HttpResponse<String> response) throws IOException {
        return new ObjectMapper().readTree(response.body());
    }

    private static List<String> orderIds(HttpResponse<String> response) throws IOException {
        List<String> orderIds = new ArrayList<>();
        json(response).get("orderIds").forEach(id -> orderIds.add(id.asText()));
        return orderIds;
    }

    private static List<Order> savedOrders() throws StoreException {
        try (OrderStore store = openStore()) {
            return store.findByIdRange("A001", "Z999");
        }
    }

    /** 뒤를 공백으로 채워 크기를 맞춘 올바른 XML. */
    private static byte[] padded(int size) {
        byte[] xml = TWO_ITEMS.getBytes(MS949);
        byte[] body = Arrays.copyOf(xml, size);
        Arrays.fill(body, xml.length, size, (byte) ' ');
        return body;
    }

    private static String item(String userId, String itemId) {
        return "<ITEM><USER_ID>" + userId + "</USER_ID><ITEM_ID>" + itemId
                + "</ITEM_ID><ITEM_NAME>티셔츠</ITEM_NAME><PRICE>20000</PRICE></ITEM>";
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }
}
