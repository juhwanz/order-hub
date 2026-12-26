package eai.flow;

import eai.flow.ShipmentStore.InsertResult;
import eai.flow.StoreException.Kind;
import eai.history.HistoryEntry;
import eai.history.HistoryEntry.Result;
import eai.history.HistoryEntry.Step;
import eai.history.HistoryException;
import eai.history.HistoryStore;
import eai.model.Order;
import eai.model.Shipment;
import eai.transform.ShipmentMapper;

import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * IF-03 배송 전달. 배송을 먼저 저장하고 주문의 STATUS를 나중에 바꾼다.
 * 그 사이에 멈추면 STATUS가 RECEIVED로 남아 다음 실행이 다시 시도하고, 중복은 SHIPMENT_TB의 PK가 막는다.
 */
public final class ShipmentFlow {

    private static final Logger LOG = Logger.getLogger(ShipmentFlow.class.getName());

    private enum Outcome {
        DELIVERED, FAILED,
        /** 연결을 더 쓸 수 없다. 남은 주문은 다음 실행에 맡긴다. */
        FAILED_AND_STOP
    }

    private final StoreFactory<OrderStore> orderStores;
    private final StoreFactory<ShipmentStore> shipmentStores;
    private final HistoryStore history;
    /** 종료를 요청하는 스레드와 배송을 전달하는 스레드가 다르다. */
    private volatile boolean stopRequested;
    /**
     * 처리하다 실행이 끝나 버린 주문. 다음 실행에서 맨 뒤로 보낸다. 가장 최근에 실패한 주문이 마지막이다.
     * 그러지 않으면 행이 잠긴 주문 하나가 매번 시간을 넘겨 뒤의 주문이 계속 밀린다.
     */
    private final List<String> postponed = new ArrayList<>();
    /** 아직 전달하지 못한 주문에 이미 남긴 이력. 계속 실패하는 주문이 실행할 때마다 같은 이력을 쌓지 않게 한다. */
    private final Set<HistoryEntry> recorded = new HashSet<>();

    public ShipmentFlow(
            StoreFactory<OrderStore> orderStores, StoreFactory<ShipmentStore> shipmentStores, HistoryStore history) {
        this.orderStores = orderStores;
        this.shipmentStores = shipmentStores;
        this.history = history;
    }

    /** 처리 중인 주문까지만 끝내고 다음 주문으로 넘어가지 않게 한다. */
    public void requestStop() {
        stopRequested = true;
    }

    /**
     * 아직 전달하지 않은 주문을 한 번씩 전달한다. 실패한 주문은 다음 실행에서 다시 시도한다.
     * 같은 객체로 동시에 부르지 않는다. ShipmentScheduler는 스레드 하나로 부른다.
     */
    public void deliver() {
        long startedAt = System.nanoTime();
        String txId = UUID.randomUUID().toString();
        int found = 0;
        int delivered = 0;
        try (OrderStore orders = orderStores.open()) {
            List<Order> received = postponedLast(orders.findReceived());
            found = received.size();
            if (!received.isEmpty() && !stopRequested) {
                delivered = deliverAll(txId, received, orders);
            }
        } catch (StoreException e) {
            fail(txId, Step.SAVE_SHIPMENT, Result.FAIL, null, e.getMessage());
        } catch (RuntimeException e) {
            LOG.log(Level.SEVERE, txId + " IF-03 예상하지 못한 오류가 났습니다.", e);
            fail(txId, Step.SAVE_SHIPMENT, Result.FAIL, null, "예상하지 못한 오류가 났습니다.");
        }
        LOG.info("%s IF-03 대상 %d건, 전달 %d건, %dms".formatted(
                txId, found, delivered, (System.nanoTime() - startedAt) / 1_000_000));
    }

    private List<Order> postponedLast(List<Order> received) {
        Set<String> receivedIds = received.stream().map(Order::orderId).collect(Collectors.toSet());
        postponed.retainAll(receivedIds);
        recorded.removeIf(entry -> !receivedIds.contains(entry.orderId()));
        List<Order> sorted = new ArrayList<>(received);
        // 미뤄지지 않은 주문은 모두 -1이라 맨 앞에 오고, 원래 순서가 유지된다.
        sorted.sort(Comparator.comparingInt(order -> postponed.indexOf(order.orderId())));
        return sorted;
    }

    private int deliverAll(String txId, List<Order> received, OrderStore orders) throws StoreException {
        int delivered = 0;
        try (ShipmentStore shipments = shipmentStores.open()) {
            for (Order order : received) {
                if (stopRequested) {
                    break;
                }
                Outcome outcome = deliverOne(txId, order, orders, shipments);
                if (outcome == Outcome.DELIVERED) {
                    delivered++;
                }
                if (outcome == Outcome.FAILED_AND_STOP) {
                    // 이미 미뤄진 주문이 또 실패했으면 다른 미뤄진 주문보다도 뒤로 보낸다.
                    postponed.remove(order.orderId());
                    postponed.add(order.orderId());
                    break;
                }
            }
        }
        return delivered;
    }

    private Outcome deliverOne(String txId, Order order, OrderStore orders, ShipmentStore shipments) {
        String orderId = order.orderId();
        Step step = Step.SAVE_SHIPMENT;
        try {
            Shipment shipment = ShipmentMapper.toShipment(order);
            boolean saved = shipments.insert(shipment) == InsertResult.SAVED;
            record(HistoryEntry.now(txId, step, saved ? Result.SUCCESS : Result.SKIP, orderId, shipment.shipmentId(),
                    saved ? null : "이미 저장된 배송입니다."));

            step = Step.UPDATE_STATUS;
            boolean changed = orders.markShipped(orderId);
            record(HistoryEntry.now(txId, step, changed ? Result.SUCCESS : Result.SKIP, orderId, null,
                    changed ? null : "다른 실행이 먼저 상태를 바꿨습니다."));
            return Outcome.DELIVERED;
        } catch (StoreException e) {
            boolean unknown = e.kind() == Kind.COMMIT_UNKNOWN;
            fail(txId, step, unknown ? Result.UNKNOWN : Result.FAIL, orderId, e.getMessage());
            return unknown || e.kind() == Kind.CONNECTION ? Outcome.FAILED_AND_STOP : Outcome.FAILED;
        } catch (RuntimeException e) {
            // 커밋한 뒤에 났을 수도 있다. 이 주문만 넘어간다. 여기서 끝내면 뒤의 주문이 매번 밀린다.
            LOG.log(Level.SEVERE, txId + " IF-03 " + orderId + " 예상하지 못한 오류가 났습니다.", e);
            fail(txId, step, Result.UNKNOWN, orderId, "예상하지 못한 오류가 났습니다.");
            return Outcome.FAILED;
        }
    }

    /** orderId가 null이면 실행 전체의 실패다. */
    private void fail(String txId, Step step, Result result, String orderId, String message) {
        LOG.warning("%s IF-03 %s %s / %s %s".formatted(
                txId, orderId == null ? "실행 전체" : orderId, step, result, message));
        record(HistoryEntry.now(txId, step, result, orderId, null, message));
    }

    /** 다음 실행은 이력이 아니라 STATUS를 보고 정한다. 이력을 남기지 못해도 배송은 계속 전달한다. */
    private void record(HistoryEntry entry) {
        boolean repeatable = entry.orderId() != null && entry.result() != Result.SUCCESS;
        if (repeatable && recorded.contains(withoutRun(entry))) {
            return;
        }
        try {
            history.record(entry);
            if (repeatable) {
                recorded.add(withoutRun(entry));
            }
        } catch (HistoryException | RuntimeException e) {
            LOG.log(Level.SEVERE, "%s IF-03 이력을 남기지 못했습니다. %s %s / %s".formatted(
                    entry.txId(), entry.orderId(), entry.step(), entry.result()), e);
        }
    }

    /** 거래 ID와 시각을 빼고 날짜만 남긴다. 같은 날의 같은 기록이면 서로 같다. 날짜별 조회에는 날마다 한 번 나와야 한다. */
    static HistoryEntry withoutRun(HistoryEntry entry) {
        return new HistoryEntry("", entry.step(), entry.result(), entry.orderId(), entry.refValue(), entry.message(),
                entry.createdAt().truncatedTo(ChronoUnit.DAYS));
    }
}
