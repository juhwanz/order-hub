package eai.flow;

import eai.model.Order;

import java.util.List;
import java.util.Optional;

/** 주문 DB. 모든 메서드는 내 지원자 키의 주문만 다룬다. */
public interface OrderStore extends AutoCloseable {

    /** 마지막 ORDER_ID. 없으면 빈 값. */
    Optional<String> findLastOrderId() throws StoreException;

    /** 번호가 문자열로 비교해 범위 안에 있는 주문. ORDER_ID 순서. B000처럼 우리가 주지 않는 번호도 나올 수 있다. */
    List<Order> findByIdRange(String firstOrderId, String lastOrderId) throws StoreException;

    /** 한 트랜잭션으로 모두 저장하고 커밋한다. 실패하면 모두 롤백한다. */
    void insertAll(List<Order> orders) throws StoreException;

    /** 아직 전달하지 않은(STATUS가 RECEIVED인) 주문. ORDER_ID 순서. */
    List<Order> findReceived() throws StoreException;

    /** 전달 여부와 관계없이 모든 주문. ORDER_ID 순서. createTime까지 채운다. */
    List<Order> findAll() throws StoreException;

    /** RECEIVED일 때만 SHIPPED로 바꾸고 커밋한다. 바꿨으면 true. */
    boolean markShipped(String orderId) throws StoreException;

    /** 어떤 예외도 던지지 않는다. 던지면 이미 정해진 저장 결과를 덮어, 저장된 주문을 실패로 답하게 된다. */
    @Override
    void close();
}
