package eai.flow;

import eai.adapter.out.JdbcOrderStore;
import eai.config.AppConfig;
import eai.flow.AccountingResult.Code;
import eai.flow.FileSendException.Kind;
import eai.history.H2HistoryStore;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.WrappedHistory;
import eai.local.LocalTables;
import eai.model.Order;
import eai.model.OrderContent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.text.Normalizer;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** docs/testing.md의 IF-02 항목 중 처리 순서와 재시도. FTP 결과 판단은 FtpAccountingFileSenderTest가 확인한다. */
class AccountingFlowTest {

    private static final AppConfig.Database DB =
            new AppConfig.Database("jdbc:h2:mem:accounting-flow;MODE=Oracle", "tester", "test-password");
    private static final String KEY = "MY-KEY";

    /** 올린 파일을 기억한다. outcomes에 있는 오류를 차례로 던지고, 다 쓰면 성공한다. */
    private static final class FakeSender implements AccountingFileSender {
        private final List<Exception> outcomes;
        private final List<String> names = new ArrayList<>();
        private String content;

        FakeSender(Exception... outcomes) {
            this.outcomes = new ArrayList<>(List.of(outcomes));
        }

        @Override
        public void send(String fileName, byte[] content) throws FileSendException {
            names.add(fileName);
            this.content = new String(content, StandardCharsets.UTF_8);
            if (!outcomes.isEmpty()) {
                switch (outcomes.removeFirst()) {
                    case FileSendException e -> throw e;
                    case RuntimeException e -> throw e;
                    default -> throw new AssertionError();
                }
            }
        }
    }

    @TempDir
    Path dir;

    /** 메모리 DB는 연결이 하나도 없으면 사라진다. */
    private Connection orderDb;
    private H2HistoryStore history;

    @BeforeEach
    void open() throws Exception {
        orderDb = LocalTables.openOrders(DB);
        history = H2HistoryStore.open(dir.resolve("history"));
    }

    @AfterEach
    void close() throws Exception {
        history.close();
        orderDb.close();
    }

    @Test
    void 내_주문_전체를_한_파일로_올리고_주문마다_이력을_남긴다() throws Exception {
        saveOrders(KEY, "A001", "A002");
        saveOrders("OTHER-KEY", "A003");
        try (OrderStore store = openOrders()) {
            store.markShipped("A001");
        }
        FakeSender sender = new FakeSender();

        AccountingResult result = flow(sender).send();

        assertEquals(Code.SENT, result.code());
        assertEquals(2, result.orderCount());
        assertEquals(sender.names, List.of(result.fileName()));
        assertTrue(result.fileName().matches("주문목록_홍길동_\\d{8}_\\d{9}\\.csv"), result.fileName());
        assertEquals(List.of("A001", "A002"),
                sender.content.lines().skip(1).map(line -> line.substring(0, 4)).toList());
        assertFalse(sender.content.contains("서울") || sender.content.contains("SHIPPED"), sender.content);

        assertEquals(List.of("CREATE_FILE/SUCCESS", "UPLOAD_FTP/SUCCESS"), requestSteps());
        assertEquals(result.fileName(), history.findByOrderId("A002").getFirst().refValue());
        assertEquals(1, history.findByOrderId("A001").size());
        assertEquals(List.of(), history.findByOrderId("A003"));
    }

    /** macOS에서 온 이름은 자모가 분리되어 있을 수 있다. */
    @Test
    void 파일명의_한글은_완성형으로_통일한다() throws Exception {
        saveOrders(KEY, "A001");
        String separated = Normalizer.normalize("홍길동", Normalizer.Form.NFD);

        AccountingResult result =
                new AccountingFlow(AccountingFlowTest::openOrders, new FakeSender(), history, separated, 3).send();

        assertTrue(result.fileName().startsWith("주문목록_홍길동_"), result.fileName());
    }

    @Test
    void 주문이_없으면_파일을_만들지_않는다() throws Exception {
        saveOrders("OTHER-KEY", "A001");
        FakeSender sender = new FakeSender();

        AccountingResult result = flow(sender).send();

        assertEquals(Code.NO_ORDER, result.code());
        assertNull(result.fileName());
        assertEquals(0, result.orderCount());
        assertEquals(List.of(), sender.names);
        assertEquals(List.of("CREATE_FILE/SKIP"), requestSteps());
    }

    @Test
    void 주문을_조회하지_못하면_올리지_않고_실패를_남긴다() throws Exception {
        FakeSender sender = new FakeSender();
        StoreFactory<OrderStore> broken = () -> {
            throw new StoreException(StoreException.Kind.CONNECTION, "만든 오류");
        };

        AccountingResult result = new AccountingFlow(broken, sender, history, "홍길동", 3).send();

        assertEquals(Code.ORDER_READ_FAILED, result.code());
        assertEquals(List.of(), sender.names);
        assertEquals(List.of("CREATE_FILE/FAIL"), requestSteps());
    }

    /** 올리다 죽으면 이 기록으로만 어떤 파일이 FTP에 남았을 수 있는지 안다. */
    @Test
    void 시도할_때마다_올리기_전에_파일명과_크기를_남긴다() throws Exception {
        saveOrders(KEY, "A001");
        List<String> names = new ArrayList<>();
        flow((fileName, content) -> {
            names.add(fileName);
            try {
                HistoryEntry created = today(Result.SUCCESS).getLast();
                assertEquals(Step.CREATE_FILE, created.step());
                assertEquals(fileName, created.refValue());
                assertTrue(created.message().contains(content.length + "바이트"), created.message());
            } catch (HistoryException e) {
                throw new IllegalStateException(e);
            }
            if (names.size() == 1) {
                throw failure(Kind.NOT_COMPLETED);
            }
        }).send();

        assertEquals(2, names.size());
        assertEquals(List.of(), today(Result.UNKNOWN));
    }

    // 재시도

    @Test
    void 실패가_확실하면_새_파일명으로_다시_올린다() throws Exception {
        saveOrders(KEY, "A001");
        FakeSender sender = new FakeSender(failure(Kind.NOT_COMPLETED));

        AccountingResult result = flow(sender).send();

        assertEquals(Code.SENT, result.code());
        assertEquals(2, new HashSet<>(sender.names).size());
        assertEquals(sender.names.getLast(), result.fileName());
        assertEquals(List.of("CREATE_FILE/SUCCESS", "UPLOAD_FTP/FAIL",
                "CREATE_FILE/SUCCESS", "UPLOAD_FTP/SUCCESS"), requestSteps());
        assertEquals(sender.names.getFirst(), today(Result.FAIL).getFirst().refValue());
        assertEquals(1, history.findByOrderId("A001").size());
    }

    @Test
    void 정한_횟수만큼_실패하면_그만두고_주문은_그대로다() throws Exception {
        saveOrders(KEY, "A001");
        FakeSender sender = new FakeSender(failure(Kind.NOT_COMPLETED), failure(Kind.NOT_COMPLETED),
                failure(Kind.NOT_COMPLETED));

        AccountingResult result = flow(sender).send();

        assertEquals(Code.FTP_UPLOAD_FAILED, result.code());
        assertEquals(3, new HashSet<>(sender.names).size());
        assertEquals(sender.names, today(Result.FAIL).stream().map(HistoryEntry::refValue).toList());
        assertEquals(List.of(), history.findByOrderId("A001"));
        assertEquals(1, count("STATUS = 'RECEIVED'"));
    }

    @Test
    void 올라갔는지_모르면_다시_올리지_않고_파일명을_알린다() throws Exception {
        saveOrders(KEY, "A001");
        for (Exception error : List.of(failure(Kind.UNKNOWN), new IllegalStateException("만든 오류"))) {
            FakeSender sender = new FakeSender(error);

            AccountingResult result = flow(sender).send();

            assertEquals(Code.FTP_RESULT_UNKNOWN, result.code());
            assertEquals(1, sender.names.size());
            assertTrue(result.message().contains(sender.names.getFirst()), result.message());
            assertEquals(sender.names.getFirst(), today(Result.UNKNOWN).getLast().refValue());
        }
        assertEquals(2, today(Result.UNKNOWN).size());
        assertEquals(List.of(), history.findByOrderId("A001"));
    }

    @Test
    void 종료_요청을_받으면_다음_시도로_넘어가지_않는다() throws Exception {
        saveOrders(KEY, "A001");
        AtomicInteger attempts = new AtomicInteger();
        AccountingFlow[] flow = new AccountingFlow[1];
        flow[0] = flow((fileName, content) -> {
            attempts.incrementAndGet();
            flow[0].requestStop();
            throw failure(Kind.NOT_COMPLETED);
        });

        AccountingResult result = flow[0].send();

        assertEquals(Code.FTP_UPLOAD_FAILED, result.code());
        assertEquals(1, attempts.get());
        assertTrue(today(Result.FAIL).getLast().message().contains("종료"));

        // 종료 요청 뒤에 처리를 시작한 요청도 올리지 않는다.
        assertEquals(Code.FTP_UPLOAD_FAILED, flow[0].send().code());
        assertEquals(1, attempts.get());
    }

    @Test
    void 종료_요청_때_처리_중이던_업로드가_성공하면_성공으로_끝낸다() throws Exception {
        saveOrders(KEY, "A001");
        AccountingFlow[] flow = new AccountingFlow[1];
        flow[0] = flow((fileName, content) -> flow[0].requestStop());

        assertEquals(Code.SENT, flow[0].send().code());
        assertEquals(List.of("CREATE_FILE/SUCCESS", "UPLOAD_FTP/SUCCESS"), requestSteps());
    }

    /** 기다리게 하면 FTP가 멈춘 동안 회계 요청이 HTTP 스레드를 모두 차지해 주문을 받지 못한다. */
    @Test
    void 처리_중에_온_요청은_기다리지_않고_거절하고_끝난_뒤에는_다시_받는다() throws Exception {
        saveOrders(KEY, "A001");
        CountDownLatch uploading = new CountDownLatch(1);
        CountDownLatch resume = new CountDownLatch(1);
        AtomicInteger uploads = new AtomicInteger();
        AccountingFlow flow = flow((fileName, content) -> {
            uploads.incrementAndGet();
            uploading.countDown();
            await(resume);
        });
        CompletableFuture<AccountingResult> first = CompletableFuture.supplyAsync(flow::send);
        await(uploading);

        AccountingResult second = CompletableFuture.supplyAsync(flow::send).get(10, TimeUnit.SECONDS);

        assertEquals(Code.ACCOUNTING_IN_PROGRESS, second.code());
        assertEquals(1, uploads.get());
        resume.countDown();
        assertEquals(Code.SENT, first.get(30, TimeUnit.SECONDS).code());
        // 거절한 요청은 이력을 남기지 않는다.
        assertEquals(List.of("CREATE_FILE/SUCCESS", "UPLOAD_FTP/SUCCESS"), requestSteps());
        assertEquals(Code.SENT, flow.send().code());
    }

    @Test
    void 이력을_남기지_못해도_파일은_올린다() throws Exception {
        saveOrders(KEY, "A001");
        FakeSender sender = new FakeSender();

        AccountingResult result = new AccountingFlow(AccountingFlowTest::openOrders, sender,
                new WrappedHistory(history) {
                    @Override
                    public void recordAll(List<HistoryEntry> entries) throws HistoryException {
                        throw new HistoryException("만든 오류", null);
                    }
                }, "홍길동", 3).send();

        assertEquals(Code.SENT, result.code());
        assertEquals(1, sender.names.size());
    }

    // 도우미

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(30, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private AccountingFlow flow(AccountingFileSender sender) {
        return new AccountingFlow(AccountingFlowTest::openOrders, sender, history, "홍길동", 3);
    }

    private static FileSendException failure(Kind kind) {
        return new FileSendException(kind, "만든 오류");
    }

    private static OrderStore openOrders() throws StoreException {
        return JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, KEY);
    }

    private static void saveOrders(String applicantKey, String... orderIds) throws StoreException {
        try (OrderStore store = JdbcOrderStore.open(DB, LocalTables.TIMEOUTS, applicantKey)) {
            store.insertAll(Stream.of(orderIds).map(orderId -> new Order(orderId,
                    new OrderContent("U1", "I1", "김철수", "서울", "티셔츠", "20000"))).toList());
        }
    }

    /** 주문 하나가 아니라 요청 전체에 대한 기록. 남긴 순서로 돌려준다. */
    private List<String> requestSteps() throws HistoryException {
        List<HistoryEntry> entries = new ArrayList<>();
        for (Result result : Result.values()) {
            entries.addAll(today(result));
        }
        return entries.stream().filter(entry -> entry.orderId() == null)
                .sorted(Comparator.comparing(HistoryEntry::createdAt))
                .map(entry -> entry.step() + "/" + entry.result()).toList();
    }

    private List<HistoryEntry> today(Result result) throws HistoryException {
        return history.findByResult(result, LocalDate.now(ZoneId.of("Asia/Seoul")));
    }

    private int count(String condition) throws SQLException {
        try (PreparedStatement statement = orderDb.prepareStatement(
                "SELECT COUNT(*) FROM ORDER_TB WHERE " + condition);
             ResultSet rows = statement.executeQuery()) {
            rows.next();
            return rows.getInt(1);
        }
    }
}
