package eai.model;

import java.util.ArrayList;
import java.util.List;

/** 주문 번호를 받기 전의 주문 내용. 상품 1건이 주문 1건이다. */
public record OrderContent(
        String userId, String itemId, String name, String address, String itemName, String price) {

    /** 값이 다른 컬럼의 이름. 이력에 남기므로 값은 돌려주지 않는다. */
    public List<String> differentColumns(OrderContent other) {
        List<String> columns = new ArrayList<>();
        if (!userId.equals(other.userId)) {
            columns.add("USER_ID");
        }
        if (!itemId.equals(other.itemId)) {
            columns.add("ITEM_ID");
        }
        if (!name.equals(other.name)) {
            columns.add("NAME");
        }
        if (!address.equals(other.address)) {
            columns.add("ADDRESS");
        }
        if (!itemName.equals(other.itemName)) {
            columns.add("ITEM_NAME");
        }
        if (!price.equals(other.price)) {
            columns.add("PRICE");
        }
        return columns;
    }

    /** record의 기본 toString은 이름과 주소까지 보여 준다. */
    @Override
    public String toString() {
        return "OrderContent[" + userId + "/" + itemId + "]";
    }
}
