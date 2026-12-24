package eai.model;

/** 번호를 받은 주문. ORDER_TB 한 행이다. */
public record Order(String orderId, OrderContent content) {
}
