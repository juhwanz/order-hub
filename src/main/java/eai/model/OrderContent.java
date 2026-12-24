package eai.model;

/** 주문 번호를 받기 전의 주문 내용. 상품 1건이 주문 1건이다. */
public record OrderContent(
        String userId, String itemId, String name, String address, String itemName, String price) {

    /** record의 기본 toString은 이름과 주소까지 보여 준다. */
    @Override
    public String toString() {
        return "OrderContent[" + userId + "/" + itemId + "]";
    }
}
