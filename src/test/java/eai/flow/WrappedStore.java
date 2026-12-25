package eai.flow;

import eai.model.Order;

import java.util.List;
import java.util.Optional;

/** 진짜 주문 저장소에 그대로 넘긴다. 테스트에서 필요한 메서드만 바꿔 오류를 끼워 넣는다. */
public class WrappedStore implements OrderStore {
    private final OrderStore store;

    public WrappedStore(OrderStore store) {
        this.store = store;
    }

    @Override
    public Optional<String> findLastOrderId() throws StoreException {
        return store.findLastOrderId();
    }

    @Override
    public List<Order> findByIdRange(String first, String last) throws StoreException {
        return store.findByIdRange(first, last);
    }

    @Override
    public void insertAll(List<Order> orders) throws StoreException {
        store.insertAll(orders);
    }

    @Override
    public List<Order> findReceived() throws StoreException {
        return store.findReceived();
    }

    @Override
    public List<Order> findAll() throws StoreException {
        return store.findAll();
    }

    @Override
    public boolean markShipped(String orderId) throws StoreException {
        return store.markShipped(orderId);
    }

    @Override
    public void close() {
        store.close();
    }
}
