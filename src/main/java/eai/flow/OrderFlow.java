package eai.flow;

import eai.flow.OrderResult.Code;
import eai.flow.StoreException.Kind;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.HistoryStore;
import eai.history.Reservation;
import eai.model.Order;
import eai.model.OrderContent;
import eai.transform.AssembledOrders;
import eai.transform.InvalidXmlException;
import eai.transform.OrderAssembler;
import eai.transform.OrderIdSequence;
import eai.transform.OrderXml;
import eai.transform.OrderXmlParser;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Stream;

/**
 * IF-01 주문 저장. 저장하기 전에 주문 번호를 이력에 예약하고, 같은 XML에는 같은 번호를 쓴다.
 * 그래서 어디서 멈췄든 같은 XML을 다시 보내면 되고, 중복은 ORDER_TB의 PK가 막는다.
 */
public final class OrderFlow {

    private static final Logger LOG = Logger.getLogger(OrderFlow.class.getName());
    private static final int VALIDATION_CHUNK = 1000;

    /** 이력과 ORDER_TB가 맞지 않는다. range는 문제가 된 예약 범위이며, 예약하기 전이면 null이다. */
    private static final class MismatchException extends Exception {
        private final String range;

        MismatchException(String range, String message) {
            super(message);
            this.range = range;
        }
    }

    private final StoreFactory<OrderStore> orderStores;
    private final HistoryStore history;

    public OrderFlow(StoreFactory<OrderStore> orderStores, HistoryStore history) {
        this.orderStores = orderStores;
        this.history = history;
    }

    /** 한 번에 하나씩 처리한다. 같은 XML이 동시에 와도 두 번째는 첫 번째의 결과를 보고 판단한다. */
    public synchronized OrderResult receive(byte[] body, boolean force) {
        long startedAt = System.nanoTime();
        String txId = UUID.randomUUID().toString();
        OrderResult result = process(txId, body, force);
        LOG.info("%s IF-01 %s 저장 %d건, 제외 %d건, %dms".formatted(txId, result.code(),
                result.code() == Code.SAVED ? result.orderIds().size() : 0, result.excluded().size(),
                (System.nanoTime() - startedAt) / 1_000_000));
        return result;
    }

    private OrderResult process(String txId, byte[] body, boolean force) {
        String bodyHash = sha256(body);
        Optional<Reservation> previous;
        try {
            previous = history.findLastReservation(bodyHash);
        } catch (HistoryException e) {
            return historyUnavailable(txId, e);
        }
        if (previous.isPresent() && previous.get().finished() && !force) {
            return duplicate(txId, body, bodyHash, previous.get());
        }
        return validateAndSave(txId, body, bodyHash, previous.filter(reservation -> !reservation.finished()), force);
    }

    /**
     * 이력에는 저장이 끝났다고 남은 XML이다. 이력 파일이 다른 주문 DB의 것일 수 있으므로 주문이 있는지 확인하고 답한다.
     * 확인하지 않고 409로 답하면 보낸 쪽은 저장된 줄 알고, 주문이 빠진다.
     */
    private OrderResult duplicate(String txId, byte[] body, String bodyHash, Reservation done) {
        List<String> orderIds = OrderIdSequence.between(done.firstOrderId(), done.lastOrderId());
        Optional<AssembledOrders> assembled = assembleAgain(txId, body, orderIds.size());
        String previous = " 이전 거래 ID: " + done.txId();
        try (OrderStore store = orderStores.open()) {
            List<Order> saved = findAllSaved(store, orderIds, done.range());
            if (assembled.isPresent()) {
                requireSameContent(toOrders(orderIds, assembled.get().orders()), saved, done.range());
            }
        } catch (MismatchException e) {
            return fail(Code.HISTORY_MISMATCH, txId, e.range,
                    "이력에는 저장이 끝난 XML인데 주문 DB와 맞지 않습니다. " + e.getMessage() + previous);
        } catch (StoreException e) {
            return unknown(txId, done.range(), "저장이 끝난 주문인지 확인하지 못했습니다. " + e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, txId + " IF-01 저장이 끝난 주문을 확인하다 예상하지 못한 오류가 났습니다.", e);
            return unknown(txId, done.range(), "예상하지 못한 오류가 났습니다.");
        }

        String message = "이미 저장이 끝난 XML입니다.";
        recordOrLog(List.of(HistoryEntry.now(txId, Step.RECEIVE, Result.SKIP, null, bodyHash, message + previous)));
        if (assembled.isEmpty()) {
            message += " 제외된 상품이 있었는지는 이전 거래 ID의 VALIDATE 이력에서 확인하세요.";
        }
        return OrderResult.duplicate(txId, orderIds,
                assembled.map(AssembledOrders::excluded).orElse(List.of()), done.txId(), message);
    }

    /**
     * 첫 응답을 받지 못해 다시 보낸 쪽은 제외된 상품이 있었는지 모른다. 기존 번호만 주면 모두 저장된 줄 안다.
     * 본문이 같으면 검증 결과도 같으므로 다시 읽어 알려 준다. 저장한 뒤 검증 코드가 바뀌었으면 빈 값.
     */
    private static Optional<AssembledOrders> assembleAgain(String txId, byte[] body, int savedCount) {
        try {
            AssembledOrders assembled = OrderAssembler.assemble(OrderXmlParser.parse(body));
            if (assembled.orders().size() == savedCount) {
                return Optional.of(assembled);
            }
            LOG.warning(txId + " IF-01 저장이 끝난 XML을 다시 검증하니 상품 수가 다릅니다.");
        } catch (InvalidXmlException e) {
            LOG.warning(txId + " IF-01 저장이 끝난 XML을 다시 읽지 못했습니다. " + e.getMessage());
        }
        return Optional.empty();
    }

    /**
     * unfinished가 있으면 이전 시도에서 이미 저장됐을 수 있다. 이때 저장되지 않았다고 답하면
     * 보낸 쪽이 XML을 고쳐 다시 보내고, 해시가 달라 새 번호로 중복된다. 그래서 모든 실패에서 unfinished를 함께 본다.
     */
    private OrderResult validateAndSave(
            String txId, byte[] body, String bodyHash, Optional<Reservation> unfinished, boolean force) {
        try {
            OrderXml xml = OrderXmlParser.parse(body);
            history.record(HistoryEntry.now(txId, Step.RECEIVE, Result.SUCCESS, null, bodyHash, null));

            AssembledOrders assembled = OrderAssembler.assemble(xml);
            recordValidation(txId, assembled);
            if (assembled.orders().isEmpty()) {
                if (unfinished.isPresent() && !force) {
                    return fail(Code.HISTORY_MISMATCH, txId, unfinished.get().range(),
                            "예약한 번호가 있는데 저장할 상품이 없습니다.");
                }
                String message = "저장할 상품이 없습니다.";
                recordOrLog(List.of(HistoryEntry.now(txId, Step.SAVE_ORDER, Result.FAIL, null, null, message)));
                return new OrderResult(Code.NO_VALID_ITEM, txId, List.of(), false, assembled.excluded(), null, message);
            }
            return save(txId, assembled, unfinished, force);
        } catch (InvalidXmlException e) {
            recordOrLog(List.of(HistoryEntry.now(txId, Step.RECEIVE, Result.FAIL, null, bodyHash, e.getMessage())));
            return unfinished.isPresent() && !force
                    ? fail(Code.HISTORY_MISMATCH, txId, unfinished.get().range(),
                            "예약한 번호가 있는데 XML을 읽을 수 없습니다. " + e.getMessage())
                    : OrderResult.failed(Code.INVALID_XML, txId, e.getMessage());
        } catch (HistoryException e) {
            return historyUnavailable(txId, e);
        } catch (StoreException e) {
            return failOrUnknown(Code.ORDER_SAVE_FAILED, txId, unfinished, null, e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, txId + " IF-01 번호를 예약하기 전에 예상하지 못한 오류가 났습니다.", e);
            return failOrUnknown(Code.INTERNAL_ERROR, txId, unfinished, null, "예상하지 못한 오류가 났습니다.");
        }
    }

    /** 이전 요청을 확인하지 못했거나 시작 기록이나 예약을 남기지 못했다. 저장하면 재전송 때 중복될 수 있다. */
    private static OrderResult historyUnavailable(String txId, HistoryException e) {
        LOG.log(Level.SEVERE, txId + " IF-01 이력을 쓸 수 없어 주문을 저장하지 않았습니다.", e);
        return OrderResult.failed(Code.HISTORY_UNAVAILABLE, txId,
                "이력을 확인하거나 남길 수 없어 처리하지 않았습니다. 같은 XML을 다시 보내세요.");
    }

    private OrderResult save(String txId, AssembledOrders assembled, Optional<Reservation> unfinished, boolean force)
            throws StoreException, HistoryException {
        try (OrderStore store = orderStores.open()) {
            try {
                return reserveAndInsert(store, txId, assembled, unfinished, force);
            } catch (MismatchException e) {
                OrderResult mismatch = fail(Code.HISTORY_MISMATCH, txId, e.range, e.getMessage());
                if (!force) {
                    return mismatch;
                }
            }
            // force=true는 사람이 확인하고 보낸 것이므로 새 번호로 한 번 더 한다.
            try {
                return reserveAndInsert(store, txId, assembled, Optional.empty(), true);
            } catch (MismatchException e) {
                return fail(Code.HISTORY_MISMATCH, txId, e.range, e.getMessage());
            }
        }
    }

    private OrderResult reserveAndInsert(OrderStore store, String txId, AssembledOrders assembled,
                                         Optional<Reservation> unfinished, boolean force)
            throws StoreException, HistoryException, MismatchException {
        int count = assembled.orders().size();
        List<String> orderIds = unfinished.isPresent()
                ? reservedIds(unfinished.get(), count)
                : newIds(store, count, force);
        if (orderIds.isEmpty()) {
            return fail(Code.ORDER_ID_EXHAUSTED, txId, null, "남은 주문 번호가 부족합니다.");
        }
        String range = Reservation.range(orderIds.getFirst(), orderIds.getLast());
        history.record(HistoryEntry.now(txId, Step.RESERVE_ID, Result.SUCCESS, null, range, null));

        // 여기서부터는 저장됐을 수 있다. 확실하지 않은 오류를 실패로 남기지 않는다.
        try {
            boolean alreadySaved = insertOrConfirm(store, toOrders(orderIds, assembled.orders()), range);
            recordOrLog(savedEntries(txId, orderIds, range, alreadySaved));
            return OrderResult.saved(txId, orderIds, alreadySaved, assembled.excluded());
        } catch (StoreException e) {
            return e.kind() == Kind.COMMIT_UNKNOWN
                    ? unknown(txId, range, e.getMessage())
                    : failOrUnknown(Code.ORDER_SAVE_FAILED, txId, unfinished, range, e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, txId + " IF-01 번호를 예약한 뒤 예상하지 못한 오류가 났습니다.", e);
            return unknown(txId, range, "예상하지 못한 오류가 났습니다.");
        }
    }

    private static List<String> reservedIds(Reservation reservation, int count) throws MismatchException {
        List<String> orderIds = OrderIdSequence.between(reservation.firstOrderId(), reservation.lastOrderId());
        if (orderIds.size() != count) {
            throw new MismatchException(reservation.range(),
                    "예약한 번호는 " + orderIds.size() + "개인데 저장할 상품은 " + count + "건입니다.");
        }
        return orderIds;
    }

    /** 남은 번호가 부족하면 빈 목록. */
    private List<String> newIds(OrderStore store, int count, boolean force)
            throws StoreException, HistoryException, MismatchException {
        // 저장에 실패한 번호도 다시 주지 않도록 ORDER_TB가 아니라 예약한 번호를 기준으로 삼는다.
        String lastReserved = history.findLastReservedOrderId().orElse("");
        String lastSaved = store.findLastOrderId().orElse("");
        boolean savedWithoutReservation = lastSaved.compareTo(lastReserved) > 0;
        if (savedWithoutReservation && !force) {
            throw new MismatchException(null, "이력에 예약되지 않은 주문이 ORDER_TB에 있습니다. 마지막 번호: " + lastSaved);
        }
        String last = savedWithoutReservation ? lastSaved : lastReserved;
        return OrderIdSequence.after(last.isEmpty() ? null : last, count);
    }

    /** 새로 저장했으면 false, 이전 시도에서 이미 저장됐으면 true. */
    private static boolean insertOrConfirm(OrderStore store, List<Order> orders, String range)
            throws StoreException, MismatchException {
        try {
            store.insertAll(orders);
            return false;
        } catch (StoreException e) {
            if (e.kind() != Kind.DUPLICATE_KEY) {
                throw e;
            }
        }

        List<Order> saved;
        try {
            saved = findAllSaved(store, orders.stream().map(Order::orderId).toList(), range);
        } catch (StoreException e) {
            // 번호가 이미 있는 것까지만 알고, 이 XML의 주문인지는 확인하지 못했다.
            throw new StoreException(Kind.COMMIT_UNKNOWN, "이미 저장된 주문인지 확인하지 못했습니다. " + e.getMessage());
        }
        requireSameContent(orders, saved, range);
        return true;
    }

    /** 문자열 범위로 조회하면 A999와 B001 사이의 B000처럼 예약하지 않은 번호도 나온다. 예약한 번호만 남겨 센다. */
    private static List<Order> findAllSaved(OrderStore store, List<String> orderIds, String range)
            throws StoreException, MismatchException {
        Set<String> reserved = Set.copyOf(orderIds);
        List<Order> saved = store.findByIdRange(orderIds.getFirst(), orderIds.getLast()).stream()
                .filter(order -> reserved.contains(order.orderId())).toList();
        if (saved.size() != orderIds.size()) {
            throw new MismatchException(range,
                    "예약한 번호 " + orderIds.size() + "개 중 " + saved.size() + "개만 저장되어 있습니다.");
        }
        return saved;
    }

    private static void requireSameContent(List<Order> expected, List<Order> saved, String range)
            throws MismatchException {
        Set<String> differentColumns = new TreeSet<>();
        for (int i = 0; i < expected.size(); i++) {
            differentColumns.addAll(expected.get(i).content().differentColumns(saved.get(i).content()));
        }
        if (!differentColumns.isEmpty()) {
            throw new MismatchException(range,
                    "예약한 번호에 내용이 다른 주문이 있습니다. 다른 컬럼: " + String.join(", ", differentColumns));
        }
    }

    private static List<Order> toOrders(List<String> orderIds, List<OrderContent> contents) {
        List<Order> orders = new ArrayList<>();
        for (int i = 0; i < orderIds.size(); i++) {
            orders.add(new Order(orderIds.get(i), contents.get(i)));
        }
        return orders;
    }

    /** 제외된 상품은 수십만 건일 수 있다. 메모리가 부족해지지 않도록 나눠 만들고 나눠 쓴다. */
    private void recordValidation(String txId, AssembledOrders assembled) {
        Iterator<HistoryEntry> entries = validationEntries(txId, assembled).iterator();
        boolean recorded = true;
        while (recorded && entries.hasNext()) {
            List<HistoryEntry> chunk = new ArrayList<>();
            while (chunk.size() < VALIDATION_CHUNK && entries.hasNext()) {
                chunk.add(entries.next());
            }
            recorded = recordOrLog(chunk);
        }
    }

    /** 목록이 아니라 Stream으로 돌려줘 꺼낼 때마다 한 건씩 만든다. */
    private static Stream<HistoryEntry> validationEntries(String txId, AssembledOrders assembled) {
        Stream<HistoryEntry> invalidHeaders = assembled.invalidHeaders().stream().map(header -> HistoryEntry.now(
                txId, Step.VALIDATE, Result.FAIL, null, header.userId(), header.reason()));
        Stream<HistoryEntry> excluded = assembled.excluded().stream().map(item -> HistoryEntry.now(
                txId, Step.VALIDATE, Result.FAIL, null, idOrBlank(item.userId()) + "/" + idOrBlank(item.itemId()),
                item.reason()));
        Stream<HistoryEntry> withoutItem = assembled.usersWithoutItem().stream().map(userId -> HistoryEntry.now(
                txId, Step.VALIDATE, Result.SKIP, null, userId, "상품이 없습니다."));
        return Stream.concat(Stream.concat(invalidHeaders, excluded), withoutItem);
    }

    private static String idOrBlank(String id) {
        return id == null ? "" : id;
    }

    private static List<HistoryEntry> savedEntries(
            String txId, List<String> orderIds, String range, boolean alreadySaved) {
        List<HistoryEntry> entries = new ArrayList<>();
        for (String orderId : orderIds) {
            entries.add(alreadySaved
                    ? HistoryEntry.now(txId, Step.SAVE_ORDER, Result.SKIP, orderId, null, "이전 시도에서 이미 저장되었습니다.")
                    : HistoryEntry.now(txId, Step.SAVE_ORDER, Result.SUCCESS, orderId, null, null));
        }
        // 주문 번호가 없는 이 한 줄이 있어야 끝난 예약으로 본다.
        entries.add(HistoryEntry.now(txId, Step.SAVE_ORDER, Result.SUCCESS, null, range, null));
        return entries;
    }

    /** 이번 시도는 저장하지 못한 것이 확실할 때 쓴다. 이전 시도에서 저장됐을 수 있으면 실패라고 하지 않는다. */
    private OrderResult failOrUnknown(
            Code code, String txId, Optional<Reservation> unfinished, String range, String message) {
        return unfinished.isPresent()
                ? unknown(txId, unfinished.get().range(), message)
                : fail(code, txId, range, message);
    }

    private OrderResult unknown(String txId, String range, String cause) {
        String message = "저장됐는지 알 수 없습니다. 같은 XML을 다시 보내세요. 예약한 번호: " + range + ". " + cause;
        recordOrLog(List.of(HistoryEntry.now(txId, Step.SAVE_ORDER, Result.UNKNOWN, null, range, message)));
        return OrderResult.failed(Code.RESULT_UNKNOWN, txId, message);
    }

    private OrderResult fail(Code code, String txId, String range, String message) {
        recordOrLog(List.of(HistoryEntry.now(txId, Step.SAVE_ORDER, Result.FAIL, null, range, message)));
        return OrderResult.failed(code, txId, message);
    }

    /** 없어도 재전송 때 중복되지 않는 기록이다. 남기지 못해도 주문 처리는 계속한다. 남겼으면 true. */
    private boolean recordOrLog(List<HistoryEntry> entries) {
        try {
            history.recordAll(entries);
            return true;
        } catch (HistoryException | RuntimeException e) {
            HistoryEntry last = entries.getLast();
            LOG.log(Level.SEVERE, "%s IF-01 이력 %d건을 남기지 못했습니다. 마지막 기록: %s / %s".formatted(
                    last.txId(), entries.size(), last.step(), last.result()), e);
            return false;
        }
    }

    private static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("모든 Java에 있어야 하는 SHA-256이 없습니다.", e);
        }
    }
}
