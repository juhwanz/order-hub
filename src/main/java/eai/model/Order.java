package eai.model;

import java.time.LocalDateTime;

/** 번호를 받은 주문. ORDER_TB 한 행이다. createTime은 DB가 정하며, OrderStore.findAll로 조회했을 때만 있다. */
public record Order(String orderId, OrderContent content, LocalDateTime createTime) {

    public Order(String orderId, OrderContent content) {
        this(orderId, content, null);
    }
}
