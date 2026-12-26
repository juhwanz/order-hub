package eai.flow;

import eai.flow.AccountingResult.Code;
import eai.flow.FileSendException.Kind;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.HistoryStore;
import eai.model.Order;
import eai.transform.OrderCsvWriter;

import java.text.Normalizer;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * IF-02 회계 전달. 내 주문 전체를 파일 하나로 만들어 올린다.
 * 올린 파일은 지울 수 없으므로, 올라가지 않은 것이 확실할 때만 새 이름으로 다시 올린다.
 */
public final class AccountingFlow {

    private static final Logger LOG = Logger.getLogger(AccountingFlow.class.getName());
    private static final Duration RETRY_DELAY = Duration.ofSeconds(1);
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmssSSS");

    private final StoreFactory<OrderStore> orderStores;
    private final AccountingFileSender sender;
    private final HistoryStore history;
    private final String applicantName;
    private final int maxAttempts;
    private final AtomicBoolean running = new AtomicBoolean();
    /** 종료를 요청하는 스레드와 파일을 올리는 스레드가 다르다. */
    private volatile boolean stopRequested;

    public AccountingFlow(StoreFactory<OrderStore> orderStores, AccountingFileSender sender, HistoryStore history,
                          String applicantName, int maxAttempts) {
        this.orderStores = orderStores;
        this.sender = sender;
        this.history = history;
        // macOS에서 온 이름은 자모가 분리되어 있을 수 있다. 그대로 쓰면 목록에서 찾지 못할 수 있다.
        this.applicantName = Normalizer.normalize(applicantName, Normalizer.Form.NFC);
        this.maxAttempts = maxAttempts;
    }

    /** 처리 중인 업로드까지만 끝내고 다음 시도로 넘어가지 않게 한다. */
    public void requestStop() {
        stopRequested = true;
    }

    /**
     * 한 번에 하나씩 처리한다. 파일명이 시각으로 정해져 동시에 만들면 겹칠 수 있다.
     * 처리 중에 온 요청은 바로 거절한다. 기다리게 하면 FTP가 멈춘 동안 HTTP 스레드를 모두 차지해 주문을 받지 못한다.
     */
    public AccountingResult send() {
        String txId = UUID.randomUUID().toString();
        if (!running.compareAndSet(false, true)) {
            LOG.info(txId + " IF-02 " + Code.ACCOUNTING_IN_PROGRESS);
            return AccountingResult.failed(Code.ACCOUNTING_IN_PROGRESS, txId,
                    "다른 회계 파일을 처리하고 있습니다. 끝난 뒤 다시 요청하세요.");
        }
        try {
            return processAndLog(txId);
        } finally {
            running.set(false);
        }
    }

    private AccountingResult processAndLog(String txId) {
        long startedAt = System.nanoTime();
        AccountingResult result = process(txId);
        LOG.info("%s IF-02 %s 주문 %d건, %dms".formatted(
                txId, result.code(), result.orderCount(), (System.nanoTime() - startedAt) / 1_000_000));
        return result;
    }

    private AccountingResult process(String txId) {
        List<Order> orders;
        byte[] csv;
        // FTP가 느려도 DB 연결을 붙잡고 있지 않도록 조회만 하고 닫는다.
        try (OrderStore store = orderStores.open()) {
            orders = store.findAll();
            csv = OrderCsvWriter.write(orders);
        } catch (StoreException e) {
            return fail(Code.ORDER_READ_FAILED, txId, Step.CREATE_FILE, e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, txId + " IF-02 파일을 만들다 예상하지 못한 오류가 났습니다.", e);
            return fail(Code.INTERNAL_ERROR, txId, Step.CREATE_FILE, "예상하지 못한 오류가 났습니다.");
        }
        if (orders.isEmpty()) {
            record(List.of(HistoryEntry.now(txId, Step.CREATE_FILE, Result.SKIP, null, null, "주문이 없습니다.")));
            return AccountingResult.noOrder(txId);
        }
        return upload(txId, orders, csv);
    }

    private AccountingResult upload(String txId, List<Order> orders, byte[] csv) {
        String lastFailure = "";
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            if (attempt > 1) {
                waitBeforeRetry();
            }
            if (stopRequested) {
                return fail(Code.FTP_UPLOAD_FAILED, txId, Step.UPLOAD_FTP,
                        "프로그램을 종료하는 중이라 더 올리지 않았습니다. 다시 켠 뒤 요청하세요.");
            }
            String fileName = "주문목록_" + applicantName + "_" + FILE_TIME.format(LocalDateTime.now(SEOUL)) + ".csv";
            // 올리다 죽으면 이 기록으로만 어떤 파일이 FTP에 남았을 수 있는지 안다.
            record(List.of(HistoryEntry.now(
                    txId, Step.CREATE_FILE, Result.SUCCESS, null, fileName, "크기: " + csv.length + "바이트")));
            try {
                sender.send(fileName, csv);
                record(uploadedEntries(txId, fileName, orders));
                return AccountingResult.sent(txId, fileName, orders.size());
            } catch (FileSendException e) {
                if (e.kind() == Kind.UNKNOWN) {
                    return unknown(txId, fileName, e.getMessage());
                }
                lastFailure = e.getMessage();
                LOG.warning("%s IF-02 %d번째 업로드 실패 %s".formatted(txId, attempt, lastFailure));
                record(List.of(HistoryEntry.now(
                        txId, Step.UPLOAD_FTP, Result.FAIL, null, fileName, lastFailure)));
            } catch (RuntimeException e) {
                // 파일을 보낸 뒤에 났을 수도 있다.
                LOG.log(Level.SEVERE, txId + " IF-02 파일을 올리다 예상하지 못한 오류가 났습니다.", e);
                return unknown(txId, fileName, "예상하지 못한 오류가 났습니다.");
            }
        }
        return AccountingResult.failed(Code.FTP_UPLOAD_FAILED, txId,
                maxAttempts + "번 시도했지만 회계 파일을 올리지 못했습니다. " + lastFailure);
    }

    private static List<HistoryEntry> uploadedEntries(String txId, String fileName, List<Order> orders) {
        List<HistoryEntry> entries = new ArrayList<>();
        entries.add(HistoryEntry.now(txId, Step.UPLOAD_FTP, Result.SUCCESS, null, fileName, null));
        for (Order order : orders) {
            entries.add(HistoryEntry.now(txId, Step.UPLOAD_FTP, Result.SUCCESS, order.orderId(), fileName, null));
        }
        return entries;
    }

    private AccountingResult unknown(String txId, String fileName, String cause) {
        LOG.warning(txId + " IF-02 UPLOAD_FTP / UNKNOWN " + cause);
        record(List.of(HistoryEntry.now(txId, Step.UPLOAD_FTP, Result.UNKNOWN, null, fileName, cause)));
        return AccountingResult.failed(Code.FTP_RESULT_UNKNOWN, txId,
                "파일이 올라갔는지 알 수 없어 다시 올리지 않았습니다. FTP에서 확인하세요: " + fileName + ". " + cause);
    }

    /** 파일 하나를 올린 결과가 아니라 요청 전체의 실패다. */
    private AccountingResult fail(Code code, String txId, Step step, String message) {
        LOG.warning("%s IF-02 %s / FAIL %s".formatted(txId, step, message));
        record(List.of(HistoryEntry.now(txId, step, Result.FAIL, null, null, message)));
        return AccountingResult.failed(code, txId, message);
    }

    private void waitBeforeRetry() {
        try {
            Thread.sleep(RETRY_DELAY);
        } catch (InterruptedException e) {
            // 이 프로그램은 작업 스레드를 중단시키지 않는다. 그래도 중단됐다면 끝내라는 뜻으로 본다.
            Thread.currentThread().interrupt();
            stopRequested = true;
        }
    }

    /** 이력을 남기지 못해도 이미 올린 파일은 되돌릴 수 없다. 로그에 남기고 계속한다. */
    private void record(List<HistoryEntry> entries) {
        try {
            history.recordAll(entries);
        } catch (HistoryException | RuntimeException e) {
            HistoryEntry first = entries.getFirst();
            LOG.log(Level.SEVERE, "%s IF-02 이력 %d건을 남기지 못했습니다. %s / %s".formatted(
                    first.txId(), entries.size(), first.step(), first.result()), e);
        }
    }
}
